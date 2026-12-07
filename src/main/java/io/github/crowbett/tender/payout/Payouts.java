package io.github.crowbett.tender.payout;

import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.merchant.Party;
import io.github.crowbett.tender.settle.SettleLedger;
import io.github.crowbett.tender.settle.SettleRejectedException;
import io.github.crowbett.tender.settle.SettleUnavailableException;
import io.github.crowbett.tender.settlement.UnsettledCardMoney;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Pays merchants out once a day: each gets its available balance in settle less the card money the network has not
 * paid tender yet, moved from its settle account to tender's payouts account. A payout follows the payment operation
 * pattern: recorded PENDING under a lease before the settle transfer, which is keyed from its id, and repeated by
 * recovery when settle does not answer. Settle refusing it, because the money was spent first (a refund between the
 * balance read and the transfer), fails it, and the next run computes the payout again.
 */
@Component
class Payouts {

    static final int BATCH_SIZE = 100;
    /** Settle calls one payout's transfer can make: opening the payouts account, then the transfer. */
    static final int SETTLE_CALLS_PER_PAYOUT = 2;

    private static final Logger log = LoggerFactory.getLogger(Payouts.class);

    private final PayoutStore store;
    private final Parties parties;
    private final UnsettledCardMoney unsettled;
    private final SettleLedger settle;
    private final Clock clock;
    private final Duration lease;

    Payouts(
            PayoutStore store,
            Parties parties,
            UnsettledCardMoney unsettled,
            SettleLedger settle,
            Clock clock,
            @Value("${tender.payouts.lease:PT2M}") Duration lease) {
        Duration longest = settle.longestCall().multipliedBy(SETTLE_CALLS_PER_PAYOUT);
        if (lease.compareTo(longest) <= 0) {
            throw new IllegalStateException("tender.payouts.lease is " + lease + " but a payout can take up to "
                    + longest + "; raise the lease or lower settle's timeouts");
        }
        this.store = store;
        this.parties = parties;
        this.unsettled = unsettled;
        this.settle = settle;
        this.clock = clock;
        this.lease = lease;
    }

    /** Pays every merchant its payout for today, in UTC. */
    @Scheduled(cron = "${tender.payouts.cron:0 0 6 * * *}", zone = "UTC")
    void daily() {
        payAll(LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC));
    }

    /** Pays every merchant its payout for {@code day}, a page of merchants at a time; returns how many were paid. */
    int payAll(LocalDate day) {
        int paid = 0;
        UUID after = Parties.FIRST;
        for (List<Party> page = parties.merchants(after, BATCH_SIZE);
                !page.isEmpty();
                page = parties.merchants(after, BATCH_SIZE)) {
            for (Party merchant : page) {
                try {
                    if (pay(merchant, day)) {
                        paid++;
                    }
                } catch (RuntimeException e) {
                    // One merchant failing (settle not answering, say) must not keep the rest from being paid.
                    log.warn("Could not pay out merchant {}: {}", merchant.id(), e.toString());
                }
            }
            after = page.getLast().id();
        }
        log.info("Paid out {} merchants for {}", paid, day);
        return paid;
    }

    /**
     * Pays the merchant out for {@code day}, unless it has been or has nothing to pay out; true if a payout was paid.
     * The balance is read before what to hold back, so card money credited in between is held back, never paid out.
     */
    boolean pay(Party merchant, LocalDate day) {
        if (store.exists(merchant.id(), day)) {
            return false;
        }
        long available = settle.account(merchant.settleAccountId()).availableBalance();
        long amount = Math.subtractExact(available, unsettled.of(merchant.id()));
        if (amount <= 0) {
            return false;
        }
        payoutAccount(merchant.currency());
        UUID id = UUID.randomUUID();
        Instant now = clock.instant();
        if (!store.insert(id, merchant.id(), merchant.currency(), day, amount, now, now.plus(lease))) {
            return false;
        }
        return post(id);
    }

    /** Finishes payouts whose lease has run out: tender stopped, or settle did not answer. Returns how many it paid. */
    @Scheduled(
            fixedDelayString = "${tender.payouts.recovery-interval:PT30S}",
            initialDelayString = "${tender.payouts.recovery-interval:PT30S}")
    int recover() {
        int paid = 0;
        for (UUID id : store.stalled(clock.instant(), BATCH_SIZE)) {
            Instant now = clock.instant();
            if (store.claim(id, now, now.plus(lease)) && post(id)) {
                paid++;
            }
        }
        if (paid > 0) {
            log.info("Recovered {} payouts", paid);
        }
        return paid;
    }

    /**
     * Makes the payout's settle transfer, keyed from its id, and records the answer. False unless it is PAID: settle
     * refused it, and it is FAILED, or gave no answer, and it stays PENDING for recovery once the lease runs out.
     */
    private boolean post(UUID id) {
        PayoutView payout = store.find(id).orElseThrow();
        if (payout.status() != PayoutView.Status.PENDING) {
            return payout.status() == PayoutView.Status.PAID;
        }
        Party merchant = parties.merchant(payout.merchantId());
        try {
            UUID transfer = settle.transfer(
                            "payout-" + id,
                            merchant.settleAccountId(),
                            payoutAccount(payout.currency()),
                            payout.amount(),
                            payout.currency(),
                            "payout " + id)
                    .id();
            store.paid(id, transfer, clock.instant());
            return true;
        } catch (SettleUnavailableException e) {
            log.warn("Payout {} has no answer from settle yet: {}", id, e.getMessage());
            return false;
        } catch (SettleRejectedException e) {
            log.info("Settle refused payout {} ({}); the next run pays the merchant out again", id, e.problem());
            store.failed(id, e.problem(), clock.instant());
            return false;
        }
    }

    /** Tender's payouts account in settle for {@code currency}, opened the first time it is needed. */
    private UUID payoutAccount(String currency) {
        return store.payoutAccount(currency).orElseGet(() -> {
            UUID opened =
                    settle.openSystemAccount("payouts:" + currency, currency).id();
            store.insertPayoutAccount(currency, opened, clock.instant());
            return store.payoutAccount(currency).orElseThrow();
        });
    }
}
