package io.github.crowbett.tender.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Payments, their operations and refunds in tender's database. Writes join the caller's transaction. Every change of a
 * payment's status, and every refund's outcome, publishes a {@link PaymentEvent} in that transaction, as a Spring Data
 * repository publishes its aggregates' events: no caller can change a payment without the event. A card capture or
 * refund that succeeds also publishes a {@link CardMoneyMoved}.
 */
@Component
class PaymentStore {

    private static final String PAYMENT_COLUMNS = """
            id, merchant_id, method, customer_id, card_token, amount, currency, status, timeout_seconds,
            settle_pending_id, provider_authorization_id, expires_at, decline_reason, captured_amount, refunded_amount,
            created_at, updated_at""";
    private static final String OPERATION_COLUMNS = """
            id, payment_id, merchant_id, kind, amount, settle_key, state, idempotency_key, request_hash,
            settle_transfer_id, provider_reference, failure, created_at""";

    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;

    PaymentStore(JdbcClient jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void insert(Payment payment) {
        jdbc.sql("""
                        insert into payment (id, merchant_id, method, customer_id, card_token, amount, currency, status,
                            timeout_seconds, created_at, updated_at)
                        values (:id, :merchant, :method, :customer, :card, :amount, :currency, :status, :timeout,
                            :at, :at)
                        """)
                .param("id", payment.id())
                .param("merchant", payment.merchantId())
                .param("method", payment.method().name())
                .param("customer", payment.customerId(), Types.OTHER)
                .param("card", payment.cardToken(), Types.VARCHAR)
                .param("amount", payment.amount())
                .param("currency", payment.currency())
                .param("status", payment.status().name())
                .param("timeout", payment.timeoutSeconds())
                .param("at", utc(payment.createdAt()))
                .update();
    }

    /** The payment, locked until the transaction ends, so its state and operations change one caller at a time. */
    @Transactional(propagation = Propagation.MANDATORY)
    Optional<Payment> lock(UUID id) {
        return jdbc.sql("select " + PAYMENT_COLUMNS + " from payment where id = ? for update")
                .param(id)
                .query(PaymentStore::payment)
                .optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    Optional<Payment> lockByHold(UUID settlePendingId) {
        return jdbc.sql("select " + PAYMENT_COLUMNS + " from payment where settle_pending_id = ? for update")
                .param(settlePendingId)
                .query(PaymentStore::payment)
                .optional();
    }

    @Transactional(readOnly = true)
    Optional<Payment> find(UUID id) {
        return jdbc.sql("select " + PAYMENT_COLUMNS + " from payment where id = ?")
                .param(id)
                .query(PaymentStore::payment)
                .optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void authorized(UUID id, UUID settlePendingId, Instant expiresAt, Instant at) {
        update(
                id,
                "status = 'AUTHORIZED', settle_pending_id = :hold, expires_at = :expires",
                at,
                "hold",
                settlePendingId,
                "expires",
                utc(expiresAt));
        changed(id, at);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void authorizedByCard(UUID id, String providerAuthorizationId, Instant expiresAt, Instant at) {
        update(
                id,
                "status = 'AUTHORIZED', provider_authorization_id = :authorization, expires_at = :expires",
                at,
                "authorization",
                providerAuthorizationId,
                "expires",
                utc(expiresAt));
        changed(id, at);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void declined(UUID id, String reason, Instant at) {
        update(id, "status = 'DECLINED', decline_reason = :reason", at, "reason", reason);
        changed(id, at);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void captured(UUID id, long amount, Instant at) {
        update(id, "status = 'CAPTURED', captured_amount = :amount", at, "amount", amount);
        changed(id, at);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void moved(UUID id, PaymentStatus status, Instant at) {
        update(id, "status = :status", at, "status", status.name());
        changed(id, at);
    }

    /** Adds {@code delta} (negative to give back a failed refund's share) to the refunded total. */
    @Transactional(propagation = Propagation.MANDATORY)
    void refunded(UUID id, long delta, Instant at) {
        update(id, "refunded_amount = refunded_amount + :delta", at, "delta", delta);
    }

    /** Records {@code operation}, leased to its caller until {@code leaseUntil}: the caller makes its first call. */
    @Transactional(propagation = Propagation.MANDATORY)
    void insert(Operation operation, Instant leaseUntil) {
        jdbc.sql("""
                        insert into payment_operation (id, payment_id, merchant_id, kind, amount, settle_key, state,
                            idempotency_key, request_hash, attempt_until, created_at)
                        values (:id, :payment, :merchant, :kind, :amount, :settleKey, 'PENDING', :key, :hash, :lease, :at)
                        """)
                .param("id", operation.id())
                .param("payment", operation.paymentId())
                .param("merchant", operation.merchantId())
                .param("kind", operation.kind().name())
                .param("amount", operation.amount())
                .param("settleKey", operation.settleKey())
                .param("key", operation.idempotencyKey())
                .param("hash", operation.requestHash())
                .param("lease", utc(leaseUntil))
                .param("at", utc(operation.createdAt()))
                .update();
    }

    @Transactional(readOnly = true)
    Optional<Operation> findOperation(UUID merchantId, String idempotencyKey) {
        return jdbc.sql("select " + OPERATION_COLUMNS
                        + " from payment_operation where merchant_id = ? and idempotency_key = ?")
                .params(merchantId, idempotencyKey)
                .query(PaymentStore::operation)
                .optional();
    }

    /** Read inside the transaction that holds its payment's lock, which is what serialises changes to it. */
    @Transactional(propagation = Propagation.MANDATORY)
    Operation operation(UUID id) {
        return findOperation(id).orElseThrow();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    Optional<Operation> findOperation(UUID id) {
        return jdbc.sql("select " + OPERATION_COLUMNS + " from payment_operation where id = ?")
                .param(id)
                .query(PaymentStore::operation)
                .optional();
    }

    /**
     * Takes the lease on a PENDING operation whose lease has run out, so the caller alone may make its settle call
     * until {@code until}. False if it is finished or someone else holds the lease.
     */
    @Transactional
    boolean claim(UUID operationId, Instant now, Instant until) {
        return jdbc.sql("""
                                update payment_operation set attempt_until = ?
                                where id = ? and state = 'PENDING' and attempt_until <= ?
                                """).params(utc(until), operationId, utc(now)).update() == 1;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    boolean hasOperationInFlight(UUID paymentId) {
        return jdbc.sql("select count(*) from payment_operation where payment_id = ? and state = 'PENDING'")
                        .param(paymentId)
                        .query(Long.class)
                        .single()
                > 0;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void succeeded(UUID operationId, @Nullable UUID settleTransferId, @Nullable String providerReference, Instant at) {
        jdbc.sql("""
                        update payment_operation set state = 'SUCCEEDED', settle_transfer_id = :transfer,
                            provider_reference = :reference, completed_at = :at
                        where id = :id and state = 'PENDING'
                        returning kind, payment_id, merchant_id, amount
                        """)
                .param("transfer", settleTransferId, Types.OTHER)
                .param("reference", providerReference, Types.VARCHAR)
                .param("at", utc(at))
                .param("id", operationId)
                .query(PaymentStore::completed)
                .optional()
                .ifPresent(completed -> {
                    refundCompleted(operationId, completed, at);
                    cardMoneyMoved(completed, providerReference, at);
                });
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void failed(UUID operationId, String failure, Instant at) {
        jdbc.sql("""
                        update payment_operation set state = 'FAILED', failure = ?, completed_at = ?
                        where id = ? and state = 'PENDING'
                        returning kind, payment_id, merchant_id, amount
                        """)
                .params(failure, utc(at), operationId)
                .query(PaymentStore::completed)
                .optional()
                .ifPresent(completed -> refundCompleted(operationId, completed, at));
    }

    /** What an operation that just completed was, to tell which events it needs. */
    private record Completed(Operation.Kind kind, UUID paymentId, UUID merchantId, long amount) {}

    private static Completed completed(ResultSet rs, int row) throws SQLException {
        return new Completed(
                Operation.Kind.valueOf(rs.getString("kind")),
                rs.getObject("payment_id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getLong("amount"));
    }

    /** A card capture or refund that succeeded has moved money in settle, which a settlement file should list. */
    private void cardMoneyMoved(Completed completed, @Nullable String providerReference, Instant at) {
        CardMoneyMoved.Type type = switch (completed.kind()) {
            case CAPTURE -> CardMoneyMoved.Type.CAPTURE;
            case REFUND -> CardMoneyMoved.Type.REFUND;
            case AUTHORIZE, VOID -> null;
        };
        if (type == null) {
            return;
        }
        Payment payment = find(completed.paymentId()).orElseThrow();
        if (payment.method() != PaymentMethod.CARD) {
            return;
        }
        events.publishEvent(new CardMoneyMoved(
                type,
                Objects.requireNonNull(providerReference, "a card capture or refund names the provider's record"),
                completed.paymentId(),
                completed.merchantId(),
                completed.amount(),
                payment.currency(),
                at));
    }

    private void refundCompleted(UUID operationId, Completed completed, Instant at) {
        if (completed.kind() != Operation.Kind.REFUND) {
            return;
        }
        RefundView refund = refunds(completed.paymentId()).stream()
                .filter(r -> r.id().equals(operationId))
                .findFirst()
                .orElseThrow();
        events.publishEvent(PaymentEvent.of(completed.merchantId(), refund, at));
    }

    /** Publishes the payment as {@code update} left it. */
    private void changed(UUID id, Instant at) {
        events.publishEvent(PaymentEvent.of(find(id).orElseThrow().toView(), at));
    }

    /**
     * Operations still waiting for settle's answer since before {@code createdBefore} whose lease has run out by
     * {@code now}, least recently attempted first, so one that keeps failing does not hold up the rest.
     */
    @Transactional(readOnly = true)
    List<Operation> stalled(Instant createdBefore, Instant now, int limit) {
        return jdbc.sql("select " + OPERATION_COLUMNS + """
                         from payment_operation
                        where state = 'PENDING' and created_at < ? and attempt_until <= ?
                        order by attempt_until limit ?
                        """)
                .params(utc(createdBefore), utc(now), limit)
                .query(PaymentStore::operation)
                .list();
    }

    /** Authorised payments whose hold expired before {@code cutoff}, oldest first. */
    @Transactional(readOnly = true)
    List<UUID> overdue(Instant cutoff, int limit) {
        return jdbc.sql("""
                        select id from payment where status = 'AUTHORIZED' and expires_at < ?
                        order by expires_at limit ?
                        """)
                .params(utc(cutoff), limit)
                .query((rs, n) -> rs.getObject("id", UUID.class))
                .list();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void insertRefund(UUID operationId, UUID paymentId, long amount, Instant at) {
        jdbc.sql("insert into refund (id, payment_id, amount, created_at) values (?, ?, ?, ?)")
                .params(operationId, paymentId, amount, utc(at))
                .update();
    }

    @Transactional(readOnly = true)
    List<RefundView> refunds(UUID paymentId) {
        return jdbc.sql("""
                        select r.id, r.payment_id, r.amount, o.state, r.created_at
                        from refund r join payment_operation o on o.id = r.id
                        where r.payment_id = ? order by r.created_at, r.id
                        """)
                .param(paymentId)
                .query((rs, n) -> new RefundView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("payment_id", UUID.class),
                        rs.getLong("amount"),
                        RefundView.Status.valueOf(rs.getString("state")),
                        instant(rs, "created_at")))
                .list();
    }

    private void update(UUID id, String assignments, Instant at, Object... params) {
        JdbcClient.StatementSpec statement = jdbc.sql(
                        "update payment set " + assignments + ", updated_at = :updatedAt where id = :id")
                .param("id", id)
                .param("updatedAt", utc(at));
        for (int i = 0; i < params.length; i += 2) {
            statement = statement.param((String) params[i], params[i + 1]);
        }
        statement.update();
    }

    private static Payment payment(ResultSet rs, int row) throws SQLException {
        return new Payment(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                PaymentMethod.valueOf(rs.getString("method")),
                rs.getObject("customer_id", UUID.class),
                rs.getString("card_token"),
                rs.getLong("amount"),
                rs.getString("currency"),
                PaymentStatus.valueOf(rs.getString("status")),
                rs.getLong("timeout_seconds"),
                rs.getObject("settle_pending_id", UUID.class),
                rs.getString("provider_authorization_id"),
                nullableInstant(rs, "expires_at"),
                rs.getString("decline_reason"),
                rs.getLong("captured_amount"),
                rs.getLong("refunded_amount"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static Operation operation(ResultSet rs, int row) throws SQLException {
        return new Operation(
                rs.getObject("id", UUID.class),
                rs.getObject("payment_id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                Operation.Kind.valueOf(rs.getString("kind")),
                rs.getLong("amount"),
                rs.getString("settle_key"),
                Operation.State.valueOf(rs.getString("state")),
                rs.getString("idempotency_key"),
                rs.getString("request_hash"),
                rs.getObject("settle_transfer_id", UUID.class),
                rs.getString("provider_reference"),
                rs.getString("failure"),
                instant(rs, "created_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    private static @Nullable Instant nullableInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
