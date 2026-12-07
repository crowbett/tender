package io.github.crowbett.tender.webhook;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.crowbett.tender.payment.PaymentEvent;
import io.github.crowbett.tender.payment.PaymentView;
import io.github.crowbett.tender.payment.RefundView;
import io.github.crowbett.tender.payout.PayoutEvent;
import io.github.crowbett.tender.payout.PayoutView;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.jspecify.annotations.Nullable;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * The webhook outbox. A payment or payout event for a merchant with an endpoint is written here in the transaction
 * that made the change, so an event is queued if and only if its change committed. Dispatchers claim due events with a
 * lease, record each attempt, and either mark the event delivered or schedule its next try.
 */
@Component
class WebhookOutbox {

    /** What a merchant's endpoint receives. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Body(
            UUID id,
            String type,
            Instant createdAt,
            @Nullable PaymentView payment,
            @Nullable RefundView refund,
            @Nullable PayoutView payout) {}

    enum Status {
        PENDING,
        DELIVERED,
        FAILED
    }

    /** An event a dispatcher has claimed: {@code claim} proves it still owns it when it records the outcome. */
    record Claimed(UUID id, UUID merchantId, String type, String payload, int attempts, UUID claim) {}

    /** One delivery attempt: the endpoint's status code, or why there was none. */
    record Attempt(
            Instant at,
            Duration took,
            @Nullable Integer statusCode,
            @Nullable String error) {

        boolean delivered() {
            return statusCode != null && statusCode >= 200 && statusCode < 300;
        }
    }

    static final int MAX_ERROR = 200;
    private static final String EVENT_COLUMNS = "id, type, status, next_attempt_at, delivered_at, created_at";

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final WebhookEndpoints endpoints;
    private final WebhookProperties properties;

    WebhookOutbox(JdbcClient jdbc, JsonMapper json, WebhookEndpoints endpoints, WebhookProperties properties) {
        this.jdbc = jdbc;
        this.json = json;
        this.endpoints = endpoints;
        this.properties = properties;
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    void on(PaymentEvent event) {
        queue(
                event.merchantId(),
                new Body(event.id(), event.type(), event.occurredAt(), event.payment(), event.refund(), null));
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    void on(PayoutEvent event) {
        queue(event.merchantId(), new Body(event.id(), event.type(), event.occurredAt(), null, null, event.payout()));
    }

    private void queue(UUID merchantId, Body body) {
        if (endpoints.find(merchantId).isEmpty()) {
            return;
        }
        String payload = json.writeValueAsString(body);
        jdbc.sql("""
                        insert into webhook_event (id, merchant_id, type, payload, next_attempt_at, created_at)
                        values (?, ?, ?, ?, ?, ?)
                        """)
                .params(body.id(), merchantId, body.type(), payload, utc(body.createdAt()), utc(body.createdAt()))
                .update();
    }

    /**
     * Claims up to {@code limit} due events, oldest first, until {@code leaseUntil}. Rows another dispatcher is claiming
     * are skipped rather than waited for, so dispatchers on several instances share the work.
     */
    @Transactional
    List<Claimed> claim(Instant now, Instant leaseUntil, int limit) {
        UUID claim = UUID.randomUUID();
        return jdbc.sql("""
                        update webhook_event set claimed_by = :claim, next_attempt_at = :leaseUntil
                        where id in (
                            select id from webhook_event
                            where status = 'PENDING' and next_attempt_at <= :now
                            order by next_attempt_at
                            limit :limit
                            for update skip locked)
                        returning id, merchant_id, type, payload, attempts
                        """)
                .param("claim", claim)
                .param("leaseUntil", utc(leaseUntil))
                .param("now", utc(now))
                .param("limit", limit)
                .query((rs, n) -> new Claimed(
                        rs.getObject("id", UUID.class),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getString("type"),
                        rs.getString("payload"),
                        rs.getInt("attempts"),
                        claim))
                .list();
    }

    /**
     * Records the attempt, then marks the event delivered, schedules its next try, or marks it FAILED after the last.
     * The attempt is a fact and is always kept; the event changes only if this dispatcher still holds its claim, so a
     * replay asked for during the attempt stands.
     */
    @Transactional
    void record(Claimed event, Attempt attempt) {
        String error = attempt.error();
        jdbc.sql("""
                        insert into webhook_attempt (id, event_id, attempted_at, duration_ms, status_code, error)
                        values (:id, :event, :at, :took, :status, :error)
                        """)
                .param("id", UUID.randomUUID())
                .param("event", event.id())
                .param("at", utc(attempt.at()))
                .param("took", attempt.took().toMillis())
                .param("status", attempt.statusCode(), Types.INTEGER)
                .param("error", error == null ? null : bounded(error), Types.VARCHAR)
                .update();
        Instant done = attempt.at().plus(attempt.took());
        if (attempt.delivered()) {
            jdbc.sql("""
                            update webhook_event set status = 'DELIVERED', delivered_at = ?, claimed_by = null
                            where id = ? and claimed_by = ?
                            """).params(utc(done), event.id(), event.claim()).update();
            return;
        }
        int failures = event.attempts() + 1;
        boolean last = failures >= properties.maxAttempts();
        jdbc.sql("""
                        update webhook_event set status = ?, attempts = ?, next_attempt_at = ?, claimed_by = null
                        where id = ? and claimed_by = ?
                        """)
                .params(
                        last ? Status.FAILED.name() : Status.PENDING.name(),
                        failures,
                        utc(done.plus(backoff(failures, properties.initialBackoff(), properties.maxBackoff()))),
                        event.id(),
                        event.claim())
                .update();
    }

    /**
     * The wait after {@code failures} failed tries: {@code initialBackoff} doubled for each failure after the first, at
     * most {@code maxBackoff}, less up to a fifth at random so endpoints that failed together are not retried together.
     */
    static Duration backoff(int failures, Duration initial, Duration cap) {
        Duration wait = initial;
        for (int i = 1; i < failures && wait.compareTo(cap) < 0; i++) {
            wait = wait.multipliedBy(2);
        }
        if (wait.compareTo(cap) > 0) {
            wait = cap;
        }
        long jitter = ThreadLocalRandom.current().nextLong(wait.toMillis() / 5 + 1);
        return wait.minusMillis(jitter);
    }

    /** Sends the event again as soon as a dispatcher runs, whatever happened to it before; false if it is not theirs. */
    @Transactional
    boolean replay(UUID merchantId, UUID eventId, Instant now) {
        return jdbc.sql("""
                                update webhook_event set status = 'PENDING', attempts = 0, next_attempt_at = ?,
                                    delivered_at = null, claimed_by = null
                                where id = ? and merchant_id = ?
                                """).params(utc(now), eventId, merchantId).update() == 1;
    }

    @Transactional(readOnly = true)
    Optional<WebhookEventView> find(UUID merchantId, UUID eventId) {
        return jdbc.sql("select " + EVENT_COLUMNS + " from webhook_event where id = ? and merchant_id = ?")
                .params(eventId, merchantId)
                .query(this::view)
                .optional();
    }

    /** The merchant's most recent events, newest first, optionally only those in {@code status}. */
    @Transactional(readOnly = true)
    List<WebhookEventView> recent(UUID merchantId, @Nullable Status status, int limit) {
        return jdbc.sql("select " + EVENT_COLUMNS + """
                         from webhook_event
                        where merchant_id = :merchant and (cast(:status as varchar) is null or status = :status)
                        order by created_at desc, id
                        limit :limit
                        """)
                .param("merchant", merchantId)
                .param("status", status == null ? null : status.name(), Types.VARCHAR)
                .param("limit", limit)
                .query(this::view)
                .list();
    }

    private WebhookEventView view(ResultSet rs, int row) throws SQLException {
        UUID id = rs.getObject("id", UUID.class);
        Status status = Status.valueOf(rs.getString("status"));
        List<WebhookEventView.AttemptView> attempts = jdbc.sql("""
                        select attempted_at, duration_ms, status_code, error from webhook_attempt
                        where event_id = ? order by attempted_at, id
                        """)
                .param(id)
                .query((a, n) -> new WebhookEventView.AttemptView(
                        instant(a, "attempted_at"),
                        a.getLong("duration_ms"),
                        a.getObject("status_code", Integer.class),
                        a.getString("error")))
                .list();
        return new WebhookEventView(
                id,
                rs.getString("type"),
                status.name(),
                status == Status.PENDING ? instant(rs, "next_attempt_at") : null,
                nullableInstant(rs, "delivered_at"),
                instant(rs, "created_at"),
                attempts);
    }

    private static String bounded(String error) {
        return error.length() <= MAX_ERROR ? error : error.substring(0, MAX_ERROR);
    }

    private static OffsetDateTime utc(Instant at) {
        return at.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    private static @Nullable Instant nullableInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime at = rs.getObject(column, OffsetDateTime.class);
        return at == null ? null : at.toInstant();
    }
}
