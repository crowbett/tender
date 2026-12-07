package io.github.crowbett.tender.payment;

import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.provider.CardProvider;
import io.github.crowbett.tender.settle.SettleLedger;
import io.github.crowbett.tender.settle.SettleRejectedException;
import io.github.crowbett.tender.settle.SettleTransfer;
import io.github.crowbett.tender.settle.SettleUnavailableException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Makes the calls an operation records (to settle for a wallet payment; to the card provider, then settle, for a card
 * payment) and then records their answer: two steps, because the calls cannot be part of tender's transaction. If tender
 * stops between them, the operation stays PENDING and running it again makes the same calls with the same key, which
 * settle and the provider answer by replaying their first answers, so money moves once.
 *
 * <p>Only the holder of an operation's lease calls settle, so tender never has two calls with one key in flight. Settle
 * 0.2.0 could refuse the second of two such calls (insufficient funds, or a hold already resolved by the first) rather
 * than replay it, and recording that refusal would contradict what settle did; 0.2.1 replays it, but tender keeps its
 * own guarantee rather than lean on that. The lease outlasts the longest an operation's calls can take, which tender
 * checks at startup from the clients' timeouts and retries.
 */
@Component
class OperationRunner {

    /**
     * What the calls came to: done (with the settle transfer and provider record they made, and when an authorisation
     * expires), a definite no (and, for a hold, what became of it), or nothing definite.
     */
    sealed interface CallOutcome {
        record Succeeded(
                @Nullable UUID settleTransferId,
                @Nullable String providerReference,
                @Nullable Instant holdExpiresAt) implements CallOutcome {}

        record Rejected(String failure, @Nullable PaymentStatus holdBecame) implements CallOutcome {}

        /** No definite answer, and from whom: the service that may still be acting on the call. */
        record Unknown(Silent silent) implements CallOutcome {}
    }

    /** The service that gave no definite answer. */
    enum Silent {
        LEDGER,
        PROVIDER
    }

    private static final Logger log = LoggerFactory.getLogger(OperationRunner.class);

    private final PaymentStore store;
    private final Parties parties;
    private final SettleLedger settle;
    private final CardOperations cards;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Duration lease;

    OperationRunner(
            PaymentStore store,
            Parties parties,
            SettleLedger settle,
            CardOperations cards,
            TransactionTemplate tx,
            Clock clock,
            CardProvider provider,
            @Value("${tender.settle.lease:PT2M}") Duration lease) {
        requireLeaseOutlasts(lease, longestOperation(provider.longestCall(), settle.longestCall()));
        this.store = store;
        this.parties = parties;
        this.settle = settle;
        this.cards = cards;
        this.tx = tx;
        this.clock = clock;
        this.lease = lease;
    }

    /** How a run ended: settle's answer is recorded, settle gave none, or another caller holds the lease. */
    enum Answer {
        RECORDED,
        UNKNOWN,
        IN_PROGRESS
    }

    /** {@code silent} names who gave no answer, for an UNKNOWN result only. */
    record Result(
            PaymentView payment, Answer answer, @Nullable Silent silent) {
        Result(PaymentView payment, Answer answer) {
            this(payment, answer, null);
        }
    }

    /**
     * The longest one operation's calls can take: a card operation makes at most two provider calls (the call and, when
     * it got no answer, the question of what happened) and three settle calls (opening the clearing account, and a
     * transfer and its reversal).
     */
    static Duration longestOperation(Duration providerCall, Duration settleCall) {
        return providerCall.multipliedBy(2).plus(settleCall.multipliedBy(3));
    }

    /**
     * Refuses to start with a lease that could run out while its holder is still making the calls, which would let
     * recovery start the same calls alongside it.
     */
    static void requireLeaseOutlasts(Duration lease, Duration longestOperation) {
        if (lease.compareTo(longestOperation) <= 0) {
            throw new IllegalStateException("tender.settle.lease is " + lease
                    + " but one operation's calls can take up to " + longestOperation
                    + "; raise the lease or lower the timeouts");
        }
    }

    /** When a lease taken now runs out. */
    Instant leaseUntil(Instant now) {
        return now.plus(lease);
    }

    /** Takes the operation's lease, then runs it; if someone else holds the lease, leaves the call to them. */
    Result run(Operation operation) {
        Instant now = clock.instant();
        if (!store.claim(operation.id(), now, leaseUntil(now))) {
            // The operation first: its answer commits with the payment's change, so the payment read after it agrees.
            boolean finished = !store.findOperation(operation.merchantId(), operation.idempotencyKey())
                    .orElseThrow()
                    .isPending();
            Payment payment = store.find(operation.paymentId()).orElseThrow();
            return new Result(payment.toView(), finished ? Answer.RECORDED : Answer.IN_PROGRESS);
        }
        return runLeased(operation);
    }

    /** Calls settle for an operation whose lease the caller holds, and records the answer. */
    Result runLeased(Operation operation) {
        Payment payment = store.find(operation.paymentId()).orElseThrow();
        CallOutcome outcome = call(operation, payment);
        return Objects.requireNonNull(tx.execute(status -> complete(operation.id(), outcome)));
    }

    /** The calls alone. Safe to repeat: the key makes settle and the provider replay rather than act twice. */
    CallOutcome call(Operation operation, Payment payment) {
        return payment.method() == PaymentMethod.CARD ? cards.call(operation, payment) : walletCall(operation, payment);
    }

    private CallOutcome walletCall(Operation operation, Payment payment) {
        UUID wallet = parties.customer(payment.customer()).settleAccountId();
        UUID merchant = parties.merchant(payment.merchantId()).settleAccountId();
        String key = operation.settleKey();
        try {
            SettleTransfer transfer = switch (operation.kind()) {
                case AUTHORIZE ->
                    settle.hold(
                            key,
                            wallet,
                            merchant,
                            payment.amount(),
                            payment.currency(),
                            Duration.ofSeconds(payment.timeoutSeconds()),
                            "payment " + payment.id());
                case CAPTURE -> settle.post(key, payment.hold(), operation.amount());
                case VOID -> settle.voidHold(key, payment.hold());
                case REFUND ->
                    settle.transfer(
                            key,
                            merchant,
                            wallet,
                            operation.amount(),
                            payment.currency(),
                            "refund " + operation.id() + " of payment " + payment.id());
            };
            return new CallOutcome.Succeeded(transfer.id(), null, transfer.expiresAt());
        } catch (SettleRejectedException e) {
            return rejected(operation, e);
        } catch (SettleUnavailableException e) {
            log.warn("Operation {} on payment {} has no answer yet: {}", operation.id(), payment.id(), e.getMessage());
            return new CallOutcome.Unknown(Silent.LEDGER);
        }
    }

    private static CallOutcome rejected(Operation operation, SettleRejectedException e) {
        return switch (operation.kind()) {
            case AUTHORIZE -> new CallOutcome.Rejected(e.problem(), PaymentStatus.DECLINED);
            case REFUND -> new CallOutcome.Rejected(e.problem(), null);
            case CAPTURE, VOID -> {
                if (e.is("pending-transfer-expired")) {
                    yield new CallOutcome.Rejected("expired", PaymentStatus.EXPIRED);
                }
                if (!e.is("pending-transfer-resolved")) {
                    yield new CallOutcome.Rejected(e.problem(), null);
                }
                // Resolved by what? Settle names it once the resolution has committed; until then, ask again later.
                // Resolved the way this operation asks means by this operation, since only one runs per payment:
                // an earlier attempt with the same key, which the next call will replay.
                String resolution = e.property("resolutionType");
                if (resolution == null
                        || resolution.equals(operation.kind() == Operation.Kind.CAPTURE ? "POST" : "VOID")) {
                    yield new CallOutcome.Unknown(Silent.LEDGER);
                }
                yield "EXPIRY".equals(resolution)
                        ? new CallOutcome.Rejected("expired", PaymentStatus.EXPIRED)
                        : new CallOutcome.Rejected("resolved-by-" + resolution.toLowerCase(Locale.ROOT), null);
            }
        };
    }

    /**
     * Records settle's answer for a PENDING operation under the payment's row lock. Another runner may have recorded
     * it first (a retry and the recovery job can race); then there is nothing left to do. Called inside a transaction.
     */
    private Result complete(UUID operationId, CallOutcome outcome) {
        UUID paymentId = store.operation(operationId).paymentId();
        Payment payment = store.lock(paymentId).orElseThrow();
        Operation operation = store.operation(operationId);
        if (!operation.isPending()) {
            return new Result(payment.toView(), Answer.RECORDED);
        }
        if (outcome instanceof CallOutcome.Unknown(Silent silent)) {
            // The lease stays: the silent service may still be acting on the call, so nobody repeats it until the lease
            // runs out.
            return new Result(payment.toView(), Answer.UNKNOWN, silent);
        }
        Instant now = clock.instant();
        switch (outcome) {
            case CallOutcome.Succeeded(UUID transferId, String providerReference, Instant expiresAt) -> {
                store.succeeded(operation.id(), transferId, providerReference, now);
                switch (operation.kind()) {
                    case AUTHORIZE -> {
                        require(payment, PaymentStatus.AUTHORIZED);
                        if (payment.method() == PaymentMethod.CARD) {
                            store.authorizedByCard(
                                    payment.id(),
                                    Objects.requireNonNull(providerReference),
                                    Objects.requireNonNull(expiresAt),
                                    now);
                        } else {
                            store.authorized(
                                    payment.id(),
                                    Objects.requireNonNull(transferId),
                                    Objects.requireNonNull(expiresAt),
                                    now);
                        }
                    }
                    case CAPTURE -> {
                        require(payment, PaymentStatus.CAPTURED);
                        store.captured(payment.id(), operation.amount(), now);
                    }
                    case VOID -> {
                        require(payment, PaymentStatus.VOIDED);
                        store.moved(payment.id(), PaymentStatus.VOIDED, now);
                    }
                    case REFUND -> {
                        // The refund was counted when it was requested; now the money is back with the customer.
                    }
                }
            }
            case CallOutcome.Rejected(String failure, PaymentStatus holdBecame) -> {
                store.failed(operation.id(), failure, now);
                if (operation.kind() == Operation.Kind.AUTHORIZE) {
                    require(payment, PaymentStatus.DECLINED);
                    store.declined(payment.id(), failure, now);
                } else if (operation.kind() == Operation.Kind.REFUND) {
                    store.refunded(payment.id(), Math.negateExact(operation.amount()), now);
                } else if (holdBecame != null && payment.status().canMoveTo(holdBecame)) {
                    store.moved(payment.id(), holdBecame, now);
                }
            }
            case CallOutcome.Unknown(Silent _) -> throw new IllegalStateException("handled above");
        }
        return new Result(store.find(paymentId).orElseThrow().toView(), Answer.RECORDED);
    }

    private static void require(Payment payment, PaymentStatus next) {
        if (!payment.status().canMoveTo(next)) {
            throw new IllegalStateException(
                    "payment " + payment.id() + " cannot move from " + payment.status() + " to " + next);
        }
    }
}
