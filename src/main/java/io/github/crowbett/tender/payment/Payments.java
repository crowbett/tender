package io.github.crowbett.tender.payment;

import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.merchant.Party;
import io.github.crowbett.tender.shared.ProblemType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The merchant-facing payment operations. Each one first records its intent in tender's database, under the payment's
 * row lock and with at most one operation in flight per payment, then makes the settle call through {@link
 * OperationRunner}. A merchant's idempotency key names one operation: repeating the request, even concurrently, returns
 * that operation's result and, if it is still waiting for settle, makes the same settle call again.
 */
@Component
class Payments {

    /** What a request produced, and whether it replayed an earlier request with the same key. */
    record Outcome<T>(T body, boolean replayed) {}

    /** Paid from the wallet {@code customerId} or by the card behind the provider's {@code cardToken}: exactly one. */
    record Authorize(
            @Nullable UUID customerId, @Nullable String cardToken, long amount, String currency, long timeoutSeconds) {}

    /** The ASCII unit separator, which no key or amount contains, between the parts of a hashed value. */
    private static final String SEPARATOR = String.valueOf((char) 0x1f);

    private final PaymentStore store;
    private final OperationRunner runner;
    private final Parties parties;
    private final TransactionTemplate tx;
    private final Clock clock;

    Payments(PaymentStore store, OperationRunner runner, Parties parties, TransactionTemplate tx, Clock clock) {
        this.store = store;
        this.runner = runner;
        this.parties = parties;
        this.tx = tx;
        this.clock = clock;
    }

    Outcome<PaymentView> authorize(UUID merchantId, String key, Authorize request) {
        UUID customerId = request.customerId();
        String cardToken = request.cardToken();
        if ((customerId == null) == (cardToken == null)) {
            throw new IllegalArgumentException("a payment is paid by exactly one of a wallet and a card");
        }
        // A wallet payment's fingerprint is unchanged from before cards, so keys sent then still replay.
        String hash = customerId != null
                ? fingerprint("AUTHORIZE", customerId, request.amount(), request.currency(), request.timeoutSeconds())
                : fingerprint(
                        "AUTHORIZE", "CARD", cardToken, request.amount(), request.currency(), request.timeoutSeconds());
        Optional<Outcome<PaymentView>> replay = replay(merchantId, key, hash);
        if (replay.isPresent()) {
            return replay.get();
        }
        Party merchant = parties.merchant(merchantId);
        if (customerId != null) {
            Party customer = parties.customer(customerId);
            if (!request.currency().equals(merchant.currency())
                    || !request.currency().equals(customer.currency())) {
                throw new PaymentExceptions.CurrencyMismatch(
                        request.currency(), merchant.currency(), customer.currency());
            }
        } else if (!request.currency().equals(merchant.currency())) {
            throw new PaymentExceptions.CurrencyMismatch(request.currency(), merchant.currency());
        }
        Instant now = clock.instant();
        Payment payment = new Payment(
                UUID.randomUUID(),
                merchantId,
                customerId != null ? PaymentMethod.WALLET : PaymentMethod.CARD,
                customerId,
                cardToken,
                request.amount(),
                request.currency(),
                PaymentStatus.AUTHORIZING,
                request.timeoutSeconds(),
                null,
                null,
                null,
                null,
                0,
                0,
                now,
                now);
        return begin(merchantId, key, hash, payment.id(), () -> {
            store.insert(payment);
            return operation(payment, Operation.Kind.AUTHORIZE, payment.amount(), key, hash, now);
        });
    }

    Outcome<PaymentView> capture(UUID merchantId, String key, UUID paymentId, @Nullable Long amount) {
        String hash = fingerprint("CAPTURE", paymentId, amount == null ? "" : amount);
        return expect(
                PaymentStatus.CAPTURED,
                merchantId,
                key,
                replay(merchantId, key, hash)
                        .orElseGet(() -> begin(merchantId, key, hash, paymentId, () -> {
                            Payment payment = authorized(merchantId, paymentId);
                            long captured = amount == null ? payment.amount() : amount;
                            if (captured > payment.amount()) {
                                throw new PaymentExceptions.AmountExceedsAuthorized(
                                        paymentId, captured, payment.amount());
                            }
                            return operation(payment, Operation.Kind.CAPTURE, captured, key, hash, clock.instant());
                        })));
    }

    Outcome<PaymentView> cancel(UUID merchantId, String key, UUID paymentId) {
        String hash = fingerprint("VOID", paymentId);
        return expect(
                PaymentStatus.VOIDED,
                merchantId,
                key,
                replay(merchantId, key, hash)
                        .orElseGet(() -> begin(merchantId, key, hash, paymentId, () -> {
                            Payment payment = authorized(merchantId, paymentId);
                            return operation(
                                    payment, Operation.Kind.VOID, payment.amount(), key, hash, clock.instant());
                        })));
    }

    Outcome<RefundView> refund(UUID merchantId, String key, UUID paymentId, long amount) {
        String hash = fingerprint("REFUND", paymentId, amount);
        Outcome<PaymentView> outcome = replay(merchantId, key, hash)
                .orElseGet(() -> begin(
                        merchantId,
                        key,
                        hash,
                        paymentId,
                        () -> {
                            Payment payment = locked(merchantId, paymentId);
                            if (payment.status() != PaymentStatus.CAPTURED) {
                                throw new PaymentExceptions.WrongState(
                                        ProblemType.PAYMENT_NOT_CAPTURED, paymentId, payment.status());
                            }
                            long refundable = Math.subtractExact(payment.capturedAmount(), payment.refundedAmount());
                            if (amount > refundable) {
                                throw new PaymentExceptions.RefundExceedsCaptured(paymentId, amount, refundable);
                            }
                            return operation(payment, Operation.Kind.REFUND, amount, key, hash, clock.instant());
                        },
                        refund -> {
                            store.refunded(paymentId, amount, refund.createdAt());
                            store.insertRefund(refund.id(), paymentId, amount, refund.createdAt());
                        }));
        Operation refund = store.findOperation(merchantId, key).orElseThrow();
        RefundView view = store.refunds(outcome.body().id()).stream()
                .filter(r -> r.id().equals(refund.id()))
                .findFirst()
                .orElseThrow();
        return new Outcome<>(view, outcome.replayed());
    }

    @Transactional(readOnly = true)
    PaymentView get(UUID merchantId, UUID paymentId) {
        return store.find(paymentId)
                .filter(p -> p.merchantId().equals(merchantId))
                .map(Payment::toView)
                .orElseThrow(() -> new PaymentExceptions.NotFound(paymentId));
    }

    /**
     * Settle expired a hold: the payment resting on it is EXPIRED, unless an operation on it is still waiting for
     * settle, which will learn the same thing from settle's answer. Repeated or late events change nothing.
     */
    @Transactional
    void holdExpired(UUID settlePendingId) {
        store.lockByHold(settlePendingId).ifPresent(payment -> {
            if (payment.status() == PaymentStatus.AUTHORIZED && !store.hasOperationInFlight(payment.id())) {
                store.moved(payment.id(), PaymentStatus.EXPIRED, clock.instant());
            }
        });
    }

    /**
     * Records the operation {@code start} builds, in one transaction, then runs it. A concurrent request with the same
     * key finds the winner's operation in flight, or loses the race on the key's unique constraint, and replays the
     * winner's operation instead; an operation under a different key means the payment is busy.
     */
    private Outcome<PaymentView> begin(
            UUID merchantId, String key, String hash, UUID paymentId, Supplier<Operation> start) {
        return begin(merchantId, key, hash, paymentId, start, recorded -> {});
    }

    /** As {@link #begin(UUID, String, String, UUID, Supplier)}, also running {@code alongside} once it is recorded. */
    private Outcome<PaymentView> begin(
            UUID merchantId,
            String key,
            String hash,
            UUID paymentId,
            Supplier<Operation> start,
            Consumer<Operation> alongside) {
        Operation operation;
        try {
            operation = Objects.requireNonNull(tx.execute(status -> {
                Operation built = start.get();
                store.insert(built, runner.leaseUntil(clock.instant()));
                alongside.accept(built);
                return built;
            }));
        } catch (DuplicateKeyException | PaymentExceptions.Busy e) {
            // The operation in the way may be this very request, sent twice at once: then it is a replay.
            return replay(merchantId, key, hash).orElseThrow(() -> new PaymentExceptions.Busy(paymentId));
        }
        return new Outcome<>(answer(operation, runner.runLeased(operation)), false);
    }

    private Optional<Outcome<PaymentView>> replay(UUID merchantId, String key, String hash) {
        return store.findOperation(merchantId, key).map(operation -> {
            if (!operation.requestHash().equals(hash)) {
                throw new PaymentExceptions.KeyReused(key);
            }
            PaymentView payment = operation.isPending()
                    ? answer(operation, runner.run(operation))
                    : store.find(operation.paymentId()).orElseThrow().toView();
            return new Outcome<>(payment, true);
        });
    }

    /**
     * Settle may refuse a capture or cancel that tender allowed. If the hold expired first, the payment has moved on and
     * the problem says where it is; otherwise it is still authorised and the problem carries settle's reason. A replay
     * of that request answers the same.
     */
    private Outcome<PaymentView> expect(
            PaymentStatus status, UUID merchantId, String key, Outcome<PaymentView> outcome) {
        PaymentView payment = outcome.body();
        if (payment.status() == status) {
            return outcome;
        }
        if (payment.status() == PaymentStatus.AUTHORIZED) {
            String failure =
                    store.findOperation(merchantId, key).map(Operation::failure).orElse(null);
            throw new PaymentExceptions.LedgerRefused(payment.id(), failure == null ? "unknown" : failure);
        }
        throw new PaymentExceptions.WrongState(ProblemType.PAYMENT_NOT_AUTHORIZED, payment.id(), payment.status());
    }

    private static PaymentView answer(Operation operation, OperationRunner.Result result) {
        return switch (result.answer()) {
            case RECORDED -> result.payment();
            case UNKNOWN ->
                throw result.silent() == OperationRunner.Silent.PROVIDER
                        ? new PaymentExceptions.ProviderUnavailable(operation.paymentId())
                        : new PaymentExceptions.LedgerUnavailable(operation.paymentId());
            case IN_PROGRESS -> throw new PaymentExceptions.RequestInProgress(operation.idempotencyKey());
        };
    }

    private Payment authorized(UUID merchantId, UUID paymentId) {
        Payment payment = locked(merchantId, paymentId);
        if (payment.status() != PaymentStatus.AUTHORIZED) {
            throw new PaymentExceptions.WrongState(ProblemType.PAYMENT_NOT_AUTHORIZED, paymentId, payment.status());
        }
        return payment;
    }

    /** The merchant's payment, locked, with no other operation in flight. */
    private Payment locked(UUID merchantId, UUID paymentId) {
        Payment payment = store.lock(paymentId)
                .filter(p -> p.merchantId().equals(merchantId))
                .orElseThrow(() -> new PaymentExceptions.NotFound(paymentId));
        if (store.hasOperationInFlight(paymentId)) {
            throw new PaymentExceptions.Busy(paymentId);
        }
        return payment;
    }

    private static Operation operation(
            Payment payment, Operation.Kind kind, long amount, String key, String hash, Instant now) {
        return new Operation(
                UUID.randomUUID(),
                payment.id(),
                payment.merchantId(),
                kind,
                amount,
                settleKey(payment.merchantId(), key, kind),
                Operation.State.PENDING,
                key,
                hash,
                null,
                null,
                null,
                now);
    }

    /** The key settle sees: derived from the merchant's, so every repeat of one request makes the same settle call. */
    static String settleKey(UUID merchantId, String key, Operation.Kind kind) {
        return "tender-" + sha256(String.join(SEPARATOR, merchantId.toString(), key, kind.name()));
    }

    /** What identifies a request, so a key sent again with a different request is caught. */
    static String fingerprint(Object... parts) {
        String[] values = new String[parts.length];
        for (int i = 0; i < parts.length; i++) {
            values[i] = String.valueOf(parts[i]);
        }
        return sha256(String.join(SEPARATOR, values));
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JVM has SHA-256", e);
        }
    }
}
