package io.github.crowbett.tender.settlement;

import io.github.crowbett.tender.payment.CardMoneyMoved;
import io.github.crowbett.tender.provider.ProviderSettlementFile;
import io.github.crowbett.tender.provider.ProviderSettlementLine;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Settlement items, files, lines and discrepancies in tender's database. Writes join the caller's transaction. */
@Component
class SettlementStore {

    /** A capture or refund waiting for, or settled by, a file. */
    record Item(
            ItemType type,
            String providerReference,
            UUID paymentId,
            long amount,
            String currency,
            @Nullable String settledBy) {}

    enum ItemType {
        CAPTURE,
        REFUND
    }

    /** What a line of a file turned out to be. */
    enum Outcome {
        MATCHED,
        MISSTATED,
        DUPLICATE,
        UNKNOWN
    }

    /** What a file still needs to post, and whether it has. */
    record Posting(String id, String currency, long net, long fees, boolean posted) {}

    /** Card money tender recorded that no file has settled yet, in one currency. */
    record Unsettled(long captured, long refunded) {}

    /** Files of one currency imported but not yet posted to settle: how many, and what they move into clearing. */
    record InFlight(int files, long amount) {}

    private static final String FILE_COLUMNS = """
            f.id, f.currency, f.cutoff_at, f.line_count, f.captured, f.refunded, f.fees, f.net, f.state,
            f.network_transfer_id, f.fee_transfer_id, f.imported_at, f.posted_at,
            (select count(*) from settlement_line l where l.file_id = f.id and l.outcome = 'MATCHED') as matched""";

    private final JdbcClient jdbc;

    SettlementStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Records a capture or refund as waiting for a file; one the store already has is left as it is. */
    @Transactional(propagation = Propagation.MANDATORY)
    void insertItem(CardMoneyMoved moved) {
        jdbc.sql("""
                        insert into settlement_item
                            (type, provider_reference, payment_id, merchant_id, amount, currency, recorded_at)
                        values (?, ?, ?, ?, ?, ?, ?)
                        on conflict (type, provider_reference) do nothing
                        """)
                .params(
                        moved.type().name(),
                        moved.providerReference(),
                        moved.paymentId(),
                        moved.merchantId(),
                        moved.amount(),
                        moved.currency(),
                        utc(moved.occurredAt()))
                .update();
    }

    /** The item, locked until the transaction ends, so two files cannot both settle it. */
    @Transactional(propagation = Propagation.MANDATORY)
    Optional<Item> lockItem(ItemType type, String providerReference) {
        return jdbc.sql("""
                        select type, provider_reference, payment_id, amount, currency, settled_by from settlement_item
                        where type = ? and provider_reference = ? for update
                        """)
                .params(type.name(), providerReference)
                .query((rs, row) -> new Item(
                        ItemType.valueOf(rs.getString("type")),
                        rs.getString("provider_reference"),
                        rs.getObject("payment_id", UUID.class),
                        rs.getLong("amount"),
                        rs.getString("currency"),
                        rs.getString("settled_by")))
                .optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void settle(ItemType type, String providerReference, String fileId) {
        jdbc.sql("""
                        update settlement_item set settled_by = ?
                        where type = ? and provider_reference = ? and settled_by is null
                        """).params(fileId, type.name(), providerReference).update();
    }

    /** The last file imported for {@code currency}, from which the provider lists newer ones. */
    @Transactional(readOnly = true)
    Optional<String> lastFileId(String currency) {
        return jdbc.sql("""
                        select id from settlement_file where currency = ? order by cutoff_at desc, imported_at desc
                        limit 1
                        """).param(currency).query(String.class).optional();
    }

    /**
     * Records the file as POSTING, leased to the caller until {@code leaseUntil}; false if it was imported already, in
     * which case nothing is written.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    boolean insertFile(ProviderSettlementFile file, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                                insert into settlement_file (id, currency, cutoff_at, line_count, captured, refunded,
                                    fees, net, state, attempt_until, imported_at)
                                values (?, ?, ?, ?, ?, ?, ?, ?, 'POSTING', ?, ?)
                                on conflict (id) do nothing
                                """)
                        .params(
                                file.id(),
                                file.currency(),
                                utc(file.cutoffAt()),
                                file.lines(),
                                file.captured(),
                                file.refunded(),
                                file.fees(),
                                file.net(),
                                utc(leaseUntil),
                                utc(now))
                        .update()
                == 1;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void insertLine(String fileId, int number, ProviderSettlementLine line, Outcome outcome) {
        jdbc.sql("""
                        insert into settlement_line (file_id, line_number, type, authorization_id, refund_id, amount,
                            fee, occurred_at, outcome)
                        values (:file, :number, :type, :authorization, :refund, :amount, :fee, :at, :outcome)
                        """)
                .param("file", fileId)
                .param("number", number)
                .param("type", line.type().name())
                .param("authorization", line.authorizationId())
                .param("refund", line.refundId(), Types.VARCHAR)
                .param("amount", line.amount())
                .param("fee", line.fee())
                .param("at", utc(line.occurredAt()))
                .param("outcome", outcome.name())
                .update();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void insertDiscrepancy(
            Outcome kind,
            String currency,
            String fileId,
            int lineNumber,
            ItemType type,
            String providerReference,
            @Nullable UUID paymentId,
            long difference,
            Instant at) {
        jdbc.sql("""
                        insert into settlement_discrepancy (id, kind, currency, file_id, line_number, type,
                            provider_reference, payment_id, difference, state, opened_at)
                        values (:id, :kind, :currency, :file, :line, :type, :reference, :payment, :difference, 'OPEN',
                            :at)
                        """)
                .param("id", UUID.randomUUID())
                .param("kind", kind.name())
                .param("currency", currency)
                .param("file", fileId)
                .param("line", lineNumber)
                .param("type", type.name())
                .param("reference", providerReference)
                .param("payment", paymentId, Types.OTHER)
                .param("difference", difference)
                .param("at", utc(at))
                .update();
    }

    @Transactional(readOnly = true)
    Optional<Posting> posting(String fileId) {
        return jdbc.sql("select id, currency, net, fees, state from settlement_file where id = ?")
                .param(fileId)
                .query((rs, row) -> new Posting(
                        rs.getString("id"),
                        rs.getString("currency"),
                        rs.getLong("net"),
                        rs.getLong("fees"),
                        rs.getString("state").equals("POSTED")))
                .optional();
    }

    /** Takes the lease on a POSTING file whose lease has run out; false if it is posted or someone else holds it. */
    @Transactional
    boolean claim(String fileId, Instant now, Instant until) {
        return jdbc.sql("""
                                update settlement_file set attempt_until = ?
                                where id = ? and state = 'POSTING' and attempt_until <= ?
                                """).params(utc(until), fileId, utc(now)).update() == 1;
    }

    /** Files still POSTING whose lease has run out by {@code now}, least recently attempted first. */
    @Transactional(readOnly = true)
    List<String> stalled(Instant now, int limit) {
        return jdbc.sql("""
                        select id from settlement_file where state = 'POSTING' and attempt_until <= ?
                        order by attempt_until limit ?
                        """)
                .params(utc(now), limit)
                .query((rs, row) -> rs.getString("id"))
                .list();
    }

    @Transactional
    void posted(String fileId, @Nullable UUID networkTransferId, @Nullable UUID feeTransferId, Instant at) {
        jdbc.sql("""
                        update settlement_file set state = 'POSTED', network_transfer_id = :network,
                            fee_transfer_id = :fees, posted_at = :at
                        where id = :id and state = 'POSTING'
                        """)
                .param("network", networkTransferId, Types.OTHER)
                .param("fees", feeTransferId, Types.OTHER)
                .param("at", utc(at))
                .param("id", fileId)
                .update();
    }

    @Transactional(readOnly = true)
    List<SettlementFileView> files(String currency) {
        return jdbc.sql("select " + FILE_COLUMNS + " from settlement_file f where f.currency = ? order by f.cutoff_at")
                .param(currency)
                .query(SettlementStore::file)
                .list();
    }

    @Transactional(readOnly = true)
    Optional<SettlementFileView> file(String id) {
        return jdbc.sql("select " + FILE_COLUMNS + " from settlement_file f where f.id = ?")
                .param(id)
                .query(SettlementStore::file)
                .optional();
    }

    @Transactional(readOnly = true)
    List<DiscrepancyView> discrepancies(String currency) {
        return jdbc.sql("""
                        select id, kind, currency, file_id, line_number, type, provider_reference, payment_id,
                            difference, state, opened_at
                        from settlement_discrepancy where currency = ? order by opened_at, file_id, line_number
                        """)
                .param(currency)
                .query((rs, row) -> new DiscrepancyView(
                        rs.getObject("id", UUID.class),
                        DiscrepancyView.Kind.valueOf(rs.getString("kind")),
                        rs.getString("currency"),
                        rs.getString("file_id"),
                        rs.getInt("line_number"),
                        ItemType.valueOf(rs.getString("type")),
                        rs.getString("provider_reference"),
                        rs.getObject("payment_id", UUID.class),
                        rs.getLong("difference"),
                        DiscrepancyView.State.valueOf(rs.getString("state")),
                        instant(rs, "opened_at")))
                .list();
    }

    @Transactional(readOnly = true)
    Unsettled unsettled(String currency) {
        return jdbc.sql("""
                        select coalesce(sum(amount) filter (where type = 'CAPTURE'), 0) as captured,
                            coalesce(sum(amount) filter (where type = 'REFUND'), 0) as refunded
                        from settlement_item where currency = ? and settled_by is null
                        """)
                .param(currency)
                .query((rs, row) -> new Unsettled(rs.getLong("captured"), rs.getLong("refunded")))
                .single();
    }

    /** What open discrepancies leave in clearing beyond tender's records. */
    @Transactional(readOnly = true)
    long openDifference(String currency) {
        return jdbc.sql("""
                        select coalesce(sum(difference), 0) from settlement_discrepancy
                        where currency = ? and state = 'OPEN'
                        """).param(currency).query(Long.class).single();
    }

    @Transactional(readOnly = true)
    InFlight inFlight(String currency) {
        return jdbc.sql("""
                        select count(*) as files, coalesce(sum(captured - refunded), 0) as amount
                        from settlement_file where currency = ? and state = 'POSTING'
                        """)
                .param(currency)
                .query((rs, row) -> new InFlight(rs.getInt("files"), rs.getLong("amount")))
                .single();
    }

    private static SettlementFileView file(ResultSet rs, int row) throws SQLException {
        OffsetDateTime posted = rs.getObject("posted_at", OffsetDateTime.class);
        int lines = rs.getInt("line_count");
        int matched = rs.getInt("matched");
        return new SettlementFileView(
                rs.getString("id"),
                rs.getString("currency"),
                instant(rs, "cutoff_at"),
                lines,
                matched,
                lines - matched,
                rs.getLong("captured"),
                rs.getLong("refunded"),
                rs.getLong("fees"),
                rs.getLong("net"),
                SettlementFileView.State.valueOf(rs.getString("state")),
                rs.getObject("network_transfer_id", UUID.class),
                rs.getObject("fee_transfer_id", UUID.class),
                instant(rs, "imported_at"),
                posted == null ? null : posted.toInstant());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
