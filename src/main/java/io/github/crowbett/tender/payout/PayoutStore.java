package io.github.crowbett.tender.payout;

import io.github.crowbett.tender.payout.PayoutView.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Payouts and the payouts accounts in tender's database. Recording a payout PAID publishes a {@link PayoutEvent}. */
@Component
class PayoutStore {

    private static final String COLUMNS = """
            id, merchant_id, currency, payout_date, amount, state, settle_transfer_id, failure, created_at,
            completed_at""";

    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;

    PayoutStore(JdbcClient jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    /** Whether the merchant has a payout for {@code day} that has not failed. */
    @Transactional(readOnly = true)
    boolean exists(UUID merchantId, LocalDate day) {
        return jdbc.sql("""
                        select exists (
                            select 1 from payout where merchant_id = ? and payout_date = ? and state <> 'FAILED')
                        """).params(merchantId, day).query(Boolean.class).single();
    }

    /**
     * Records a PENDING payout, leased to the caller until {@code leaseUntil}; false if the merchant has one for the day
     * already, which the database allows only once.
     */
    @Transactional
    boolean insert(
            UUID id, UUID merchantId, String currency, LocalDate day, long amount, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                                insert into payout (id, merchant_id, currency, payout_date, amount, state, attempt_until,
                                    created_at)
                                values (?, ?, ?, ?, ?, 'PENDING', ?, ?)
                                on conflict do nothing
                                """)
                        .params(id, merchantId, currency, day, amount, utc(leaseUntil), utc(now))
                        .update()
                == 1;
    }

    @Transactional(readOnly = true)
    Optional<PayoutView> find(UUID id) {
        return jdbc.sql("select " + COLUMNS + " from payout where id = ?")
                .param(id)
                .query(PayoutStore::view)
                .optional();
    }

    /** The merchant's most recent payouts, newest first. */
    @Transactional(readOnly = true)
    List<PayoutView> list(UUID merchantId, int limit) {
        return jdbc.sql("select " + COLUMNS + " from payout where merchant_id = ? order by created_at desc limit ?")
                .params(merchantId, limit)
                .query(PayoutStore::view)
                .list();
    }

    /** Takes the lease on a PENDING payout whose lease has run out; false if it is done or someone else holds it. */
    @Transactional
    boolean claim(UUID id, Instant now, Instant until) {
        return jdbc.sql("""
                                update payout set attempt_until = ?
                                where id = ? and state = 'PENDING' and attempt_until <= ?
                                """).params(utc(until), id, utc(now)).update() == 1;
    }

    /** PENDING payouts whose lease has run out by {@code now}, least recently attempted first. */
    @Transactional(readOnly = true)
    List<UUID> stalled(Instant now, int limit) {
        return jdbc.sql("""
                        select id from payout where state = 'PENDING' and attempt_until <= ?
                        order by attempt_until limit ?
                        """)
                .params(utc(now), limit)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .list();
    }

    /** Records the payout PAID by settle's transfer and publishes {@code payout.paid}, if it was still PENDING. */
    @Transactional
    void paid(UUID id, UUID transferId, Instant at) {
        jdbc.sql("""
                        update payout set state = 'PAID', settle_transfer_id = ?, completed_at = ?
                        where id = ? and state = 'PENDING'
                        returning\s""" + COLUMNS)
                .params(transferId, utc(at), id)
                .query(PayoutStore::view)
                .optional()
                .ifPresent(payout -> events.publishEvent(PayoutEvent.paid(payout, at)));
    }

    /** Records the payout FAILED with settle's reason, if it was still PENDING. */
    @Transactional
    void failed(UUID id, String failure, Instant at) {
        jdbc.sql("""
                        update payout set state = 'FAILED', failure = ?, completed_at = ?
                        where id = ? and state = 'PENDING'
                        """).params(failure, utc(at), id).update();
    }

    @Transactional(readOnly = true)
    Optional<UUID> payoutAccount(String currency) {
        return jdbc.sql("select settle_account_id from payout_account where currency = ?")
                .param(currency)
                .query((rs, row) -> rs.getObject("settle_account_id", UUID.class))
                .optional();
    }

    @Transactional
    void insertPayoutAccount(String currency, UUID settleAccountId, Instant now) {
        jdbc.sql("""
                        insert into payout_account (currency, settle_account_id, created_at) values (?, ?, ?)
                        on conflict (currency) do nothing
                        """).params(currency, settleAccountId, utc(now)).update();
    }

    private static PayoutView view(ResultSet rs, int row) throws SQLException {
        OffsetDateTime completed = rs.getObject("completed_at", OffsetDateTime.class);
        return new PayoutView(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getString("currency"),
                rs.getObject("payout_date", LocalDate.class),
                rs.getLong("amount"),
                Status.valueOf(rs.getString("state")),
                rs.getObject("settle_transfer_id", UUID.class),
                rs.getString("failure"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                completed == null ? null : completed.toInstant());
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
