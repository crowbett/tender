package io.github.crowbett.tender.settlement;

import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.provider.CardProvider;
import io.github.crowbett.tender.provider.ProviderSettlementFile;
import io.github.crowbett.tender.provider.ProviderSettlementLine;
import io.github.crowbett.tender.settle.SettleLedger;
import io.github.crowbett.tender.settle.SettleRejectedException;
import io.github.crowbett.tender.settle.SettleUnavailableException;
import io.github.crowbett.tender.settlement.SettlementAccounts.Purpose;
import io.github.crowbett.tender.settlement.SettlementStore.Item;
import io.github.crowbett.tender.settlement.SettlementStore.ItemType;
import io.github.crowbett.tender.settlement.SettlementStore.LateItem;
import io.github.crowbett.tender.settlement.SettlementStore.Outcome;
import io.github.crowbett.tender.settlement.SettlementStore.Posting;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Imports the provider's settlement files and posts them to settle. A file is recorded with its lines, each matched to
 * the item it settles, in one transaction keyed by the provider's file id, so importing it again changes nothing. Its
 * postings then follow the payment operation pattern: recorded first (the file is POSTING), made with keys derived from
 * the file id, and repeated by recovery if tender stops or settle does not answer, which settle answers by replaying.
 *
 * <p>Settle gets two transfers per file: the network pays the file's net into clearing (or takes it, if refunds and fees
 * exceed captures), and tender's fees account covers the fees, so clearing gains exactly the captures less refunds the
 * file lists.
 *
 * <p>Each file also marks MISSING every capture or refund recorded at least the grace period before its cutoff that no
 * file has settled. A late line settling one resolves its discrepancy, and so does tender recording, later, the capture
 * or refund an UNKNOWN line named: an import first matches those.
 */
@Component
class SettlementImporter {

    static final int BATCH_SIZE = 100;
    /** Settle calls one posting can make: opening clearing, network and fees accounts, then two transfers. */
    static final int SETTLE_CALLS_PER_POSTING = 5;

    private static final Logger log = LoggerFactory.getLogger(SettlementImporter.class);

    private final SettlementStore store;
    private final SettlementAccounts accounts;
    private final CardProvider provider;
    private final SettleLedger settle;
    private final Parties parties;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Duration lease;
    private final Duration grace;

    SettlementImporter(
            SettlementStore store,
            SettlementAccounts accounts,
            CardProvider provider,
            SettleLedger settle,
            Parties parties,
            TransactionTemplate tx,
            Clock clock,
            @Value("${tender.settlement.lease:PT2M}") Duration lease,
            @Value("${tender.settlement.grace:P3D}") Duration grace) {
        Duration longest = settle.longestCall().multipliedBy(SETTLE_CALLS_PER_POSTING);
        if (lease.compareTo(longest) <= 0) {
            throw new IllegalStateException("tender.settlement.lease is " + lease
                    + " but posting a file can take up to " + longest + "; raise the lease or lower settle's timeouts");
        }
        this.store = store;
        this.accounts = accounts;
        this.provider = provider;
        this.settle = settle;
        this.parties = parties;
        this.tx = tx;
        this.clock = clock;
        this.lease = lease;
        this.grace = grace;
    }

    /** Imports new files in every currency tender takes cards in, then finishes postings left unfinished. */
    @Scheduled(
            fixedDelayString = "${tender.settlement.interval:PT5M}",
            initialDelayString = "${tender.settlement.interval:PT5M}")
    void run() {
        for (String currency : parties.clearingCurrencies()) {
            try {
                importNew(currency);
            } catch (RuntimeException e) {
                log.warn("Could not import settlement files in {}: {}", currency, e.getMessage());
            }
        }
        recover();
    }

    /**
     * Matches UNKNOWN lines to captures and refunds tender has recorded since, then imports every file the provider has
     * cut for {@code currency} since the last one imported, oldest first, and posts each; returns the ids of the files
     * imported. Stops at a file it cannot read whole, which the next run tries again.
     */
    List<String> importNew(String currency) {
        parties.clearingAccount(currency);
        accounts.account(Purpose.NETWORK, currency);
        accounts.account(Purpose.FEES, currency);
        matchLate(currency);
        List<String> imported = new ArrayList<>();
        for (ProviderSettlementFile file :
                provider.settlementFiles(currency, store.lastFileId(currency).orElse(null))) {
            if (importFile(file)) {
                imported.add(file.id());
            }
        }
        return imported;
    }

    /** Imports and posts one file; false if it was imported already, when nothing changes. */
    boolean importFile(ProviderSettlementFile file) {
        List<ProviderSettlementLine> lines = provider.settlementLines(file);
        Instant now = clock.instant();
        boolean recorded = Boolean.TRUE.equals(tx.execute(status -> record(file, lines, now)));
        if (recorded) {
            post(file.id());
        }
        return recorded;
    }

    /** Finishes postings whose lease has run out: tender stopped, or settle did not answer. Returns how many. */
    int recover() {
        int posted = 0;
        for (String fileId : store.stalled(clock.instant(), BATCH_SIZE)) {
            Instant now = clock.instant();
            if (store.claim(fileId, now, now.plus(lease)) && post(fileId)) {
                posted++;
            }
        }
        if (posted > 0) {
            log.info("Recovered the postings of {} settlement files", posted);
        }
        return posted;
    }

    /**
     * Settles, by the file that listed it, each capture or refund tender recorded after an UNKNOWN line named it, and
     * resolves the line's discrepancy; a line misstating its amount opens a MISSTATED one instead. Returns how many.
     */
    int matchLate(String currency) {
        int matched = 0;
        for (LateItem late : store.lateItems(currency)) {
            if (Boolean.TRUE.equals(tx.execute(status -> matchLate(currency, late, clock.instant())))) {
                matched++;
            }
        }
        return matched;
    }

    private boolean matchLate(String currency, LateItem late, Instant now) {
        Optional<Item> item = store.lockItem(late.type(), late.providerReference())
                .filter(i -> !i.closed() && i.currency().equals(currency));
        if (item.isEmpty() || !store.resolve(late.discrepancyId(), now)) {
            return false;
        }
        store.settle(late.type(), late.providerReference(), late.fileId());
        store.resolveMissing(late.type(), late.providerReference(), now);
        long over = Math.subtractExact(late.lineAmount(), item.get().amount());
        if (over != 0) {
            store.insertDiscrepancy(
                    Outcome.MISSTATED,
                    currency,
                    late.fileId(),
                    late.lineNumber(),
                    late.type(),
                    late.providerReference(),
                    late.paymentId(),
                    late.lineAmount(),
                    late.type() == ItemType.CAPTURE ? over : Math.negateExact(over),
                    now);
        }
        return true;
    }

    /** Records the file and matches its lines, inside a transaction; false if it was imported already. */
    private boolean record(ProviderSettlementFile file, List<ProviderSettlementLine> lines, Instant now) {
        if (!store.insertFile(file, now, now.plus(lease))) {
            return false;
        }
        int number = 0;
        for (ProviderSettlementLine line : lines) {
            number++;
            ItemType type = line.type() == ProviderSettlementLine.Type.CAPTURE ? ItemType.CAPTURE : ItemType.REFUND;
            String reference =
                    type == ItemType.CAPTURE ? line.authorizationId() : Objects.requireNonNull(line.refundId());
            // How the line moved clearing: a capture paid in adds to it, a refund taken back takes from it.
            long moved = type == ItemType.CAPTURE ? line.amount() : Math.negateExact(line.amount());
            Optional<Item> item =
                    store.lockItem(type, reference).filter(i -> i.currency().equals(file.currency()));
            Outcome outcome;
            long difference;
            if (item.isEmpty()) {
                outcome = Outcome.UNKNOWN;
                difference = moved;
            } else if (item.get().closed()) {
                outcome = Outcome.DUPLICATE;
                difference = moved;
            } else {
                store.settle(type, reference, file.id());
                store.resolveMissing(type, reference, now);
                long over = Math.subtractExact(line.amount(), item.get().amount());
                outcome = over == 0 ? Outcome.MATCHED : Outcome.MISSTATED;
                difference = type == ItemType.CAPTURE ? over : Math.negateExact(over);
            }
            store.insertLine(file.id(), number, line, outcome);
            if (outcome != Outcome.MATCHED) {
                store.insertDiscrepancy(
                        outcome,
                        file.currency(),
                        file.id(),
                        number,
                        type,
                        reference,
                        item.map(Item::paymentId).orElse(null),
                        line.amount(),
                        difference,
                        now);
            }
        }
        store.openMissing(file.currency(), file.cutoffAt().minus(grace), now);
        return true;
    }

    /**
     * Makes the file's settle transfers, with keys from its id, and records them. False if settle gave no answer: the
     * file stays POSTING under the caller's lease, and recovery repeats the calls once the lease runs out.
     */
    private boolean post(String fileId) {
        Posting posting = store.posting(fileId).orElseThrow();
        if (posting.posted()) {
            return true;
        }
        String currency = posting.currency();
        String memo = "settlement file " + fileId;
        try {
            UUID clearing = parties.clearingAccount(currency);
            UUID network = accounts.account(Purpose.NETWORK, currency);
            UUID fees = accounts.account(Purpose.FEES, currency);
            @Nullable UUID networkTransfer = null;
            if (posting.net() > 0) {
                networkTransfer = settle.transfer(
                                key(fileId, "network"), network, clearing, posting.net(), currency, memo)
                        .id();
            } else if (posting.net() < 0) {
                networkTransfer = settle.transfer(
                                key(fileId, "network"),
                                clearing,
                                network,
                                Math.negateExact(posting.net()),
                                currency,
                                memo)
                        .id();
            }
            @Nullable UUID feeTransfer = posting.fees() > 0
                    ? settle.transfer(key(fileId, "fees"), fees, clearing, posting.fees(), currency, memo)
                            .id()
                    : null;
            store.posted(fileId, networkTransfer, feeTransfer, clock.instant());
            return true;
        } catch (SettleUnavailableException e) {
            log.warn("Settlement file {} has no answer from settle yet: {}", fileId, e.getMessage());
            return false;
        } catch (SettleRejectedException e) {
            // Every account here is a SYSTEM account, which can go negative: a refusal means settle is misconfigured.
            log.error("Settle refused a posting of settlement file {}: {}", fileId, e.problem());
            return false;
        }
    }

    private static String key(String fileId, String part) {
        return "settlement-" + fileId + "-" + part;
    }
}
