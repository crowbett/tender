package io.github.crowbett.tender.settlement;

import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.settle.SettleLedger;
import io.github.crowbett.tender.settle.SettleRejectedException;
import io.github.crowbett.tender.settle.SettleUnavailableException;
import io.github.crowbett.tender.settlement.SettlementAccounts.Purpose;
import io.github.crowbett.tender.settlement.SettlementStore.Discrepancy;
import io.github.crowbett.tender.settlement.SettlementStore.Item;
import io.github.crowbett.tender.shared.DomainException;
import io.github.crowbett.tender.shared.ProblemType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Writes discrepancies off, as an operator decides, to tender's adjustments account in settle: clearing gives up what it
 * holds beyond tender's records, or is made whole for what it never got back, so it reconciles again. A write-off
 * follows the payment operation pattern: the discrepancy is WRITING_OFF, under a lease, before the settle transfer,
 * which is keyed from its id, and recovery repeats a transfer settle did not answer. A MISSING capture or refund is
 * marked written off in the same transaction, so a line arriving late finds it closed, and reports a DUPLICATE, rather
 * than settling what is being written off.
 */
@Component
class WriteOffs {

    static final int BATCH_SIZE = 100;
    /** Settle calls one write-off can make: opening clearing and the adjustments account, then the transfer. */
    static final int SETTLE_CALLS_PER_WRITE_OFF = 3;

    private static final Logger log = LoggerFactory.getLogger(WriteOffs.class);

    static final class NotFound extends DomainException {
        NotFound(UUID id) {
            super(ProblemType.NOT_FOUND, "No settlement discrepancy " + id);
        }
    }

    static final class Closed extends DomainException {
        Closed(UUID id) {
            super(ProblemType.DISCREPANCY_CLOSED, "Settlement discrepancy " + id + " was resolved");
        }
    }

    private final SettlementStore store;
    private final SettlementAccounts accounts;
    private final SettleLedger settle;
    private final Parties parties;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Duration lease;

    WriteOffs(
            SettlementStore store,
            SettlementAccounts accounts,
            SettleLedger settle,
            Parties parties,
            TransactionTemplate tx,
            Clock clock,
            @Value("${tender.settlement.lease:PT2M}") Duration lease) {
        Duration longest = settle.longestCall().multipliedBy(SETTLE_CALLS_PER_WRITE_OFF);
        if (lease.compareTo(longest) <= 0) {
            throw new IllegalStateException("tender.settlement.lease is " + lease + " but a write-off can take up to "
                    + longest + "; raise the lease or lower settle's timeouts");
        }
        this.store = store;
        this.accounts = accounts;
        this.settle = settle;
        this.parties = parties;
        this.tx = tx;
        this.clock = clock;
        this.lease = lease;
    }

    /**
     * Writes the discrepancy off and returns it: WRITTEN_OFF, or WRITING_OFF if settle has not answered yet, which
     * recovery finishes. Writing off one already written off, or being written off, changes nothing.
     *
     * @throws NotFound if there is no such discrepancy
     * @throws Closed if it was resolved, by a late line or a late capture
     */
    DiscrepancyView writeOff(UUID id) {
        Discrepancy discrepancy = store.discrepancy(id).orElseThrow(() -> new NotFound(id));
        if (discrepancy.state() == DiscrepancyView.State.OPEN) {
            accounts.account(Purpose.ADJUSTMENTS, discrepancy.currency());
            if (Boolean.TRUE.equals(tx.execute(status -> begin(discrepancy, clock.instant())))) {
                post(id);
            }
        }
        DiscrepancyView view = store.discrepancyView(id).orElseThrow();
        if (view.state() == DiscrepancyView.State.RESOLVED) {
            throw new Closed(id);
        }
        return view;
    }

    /** Finishes write-offs whose lease has run out: tender stopped, or settle did not answer. Returns how many. */
    @Scheduled(
            fixedDelayString = "${tender.settlement.recovery-interval:PT30S}",
            initialDelayString = "${tender.settlement.recovery-interval:PT30S}")
    int recover() {
        int done = 0;
        for (UUID id : store.stalledWriteOffs(clock.instant(), BATCH_SIZE)) {
            Instant now = clock.instant();
            if (store.claimWriteOff(id, now, now.plus(lease)) && post(id)) {
                done++;
            }
        }
        if (done > 0) {
            log.info("Recovered {} settlement write-offs", done);
        }
        return done;
    }

    /**
     * Moves the discrepancy to WRITING_OFF, inside a transaction; false if it is no longer OPEN. A MISSING capture or
     * refund is locked first, as an import locks it before resolving its discrepancy, and marked written off.
     */
    private boolean begin(Discrepancy discrepancy, Instant now) {
        if (discrepancy.kind() == DiscrepancyView.Kind.MISSING) {
            Optional<Item> item = store.lockItem(discrepancy.type(), discrepancy.providerReference());
            if (item.isEmpty() || item.get().closed()) {
                return false;
            }
        }
        if (!store.beginWriteOff(discrepancy.id(), now.plus(lease))) {
            return false;
        }
        if (discrepancy.kind() == DiscrepancyView.Kind.MISSING) {
            store.writeOffItem(discrepancy.type(), discrepancy.providerReference(), now);
        }
        return true;
    }

    /**
     * Makes the write-off's transfer, keyed from its id, and records it. False if settle gave no answer: it stays
     * WRITING_OFF under the caller's lease, and recovery repeats the call once the lease runs out.
     */
    private boolean post(UUID id) {
        Discrepancy discrepancy = store.discrepancy(id).orElseThrow();
        if (discrepancy.state() != DiscrepancyView.State.WRITING_OFF) {
            return discrepancy.state() == DiscrepancyView.State.WRITTEN_OFF;
        }
        String currency = discrepancy.currency();
        long excess = discrepancy.excess();
        String memo = "write-off of settlement discrepancy " + id;
        try {
            UUID clearing = parties.clearingAccount(currency);
            UUID adjustments = accounts.account(Purpose.ADJUSTMENTS, currency);
            String key = "settlement-write-off-" + id;
            UUID transfer = excess > 0
                    ? settle.transfer(key, clearing, adjustments, excess, currency, memo)
                            .id()
                    : settle.transfer(key, adjustments, clearing, Math.negateExact(excess), currency, memo)
                            .id();
            store.writtenOff(id, transfer, clock.instant());
            return true;
        } catch (SettleUnavailableException e) {
            log.warn("Write-off {} has no answer from settle yet: {}", id, e.getMessage());
            return false;
        } catch (SettleRejectedException e) {
            // Clearing and adjustments are SYSTEM accounts, which can go negative: a refusal means misconfiguration.
            log.error("Settle refused write-off {}: {}", id, e.problem());
            return false;
        }
    }
}
