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
            @Nullable String settledBy,
            boolean writtenOff) {

        /** Settled by a file, or written off: either way no file should list it again. */
        boolean closed() {
            return settledBy != null || writtenOff;
        }
    }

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

    /** An UNKNOWN line whose capture or refund tender has since recorded, still unsettled. */
    record LateItem(
            UUID discrepancyId,
            String fileId,
            int lineNumber,
            ItemType type,
            String providerReference,
            UUID paymentId,
            long lineAmount,
            long itemAmount) {}

    /** What a write-off needs of a discrepancy. */
    record Discrepancy(
            UUID id,
            DiscrepancyView.Kind kind,
            String currency,
            ItemType type,
            String providerReference,
            long amount,
            long difference,
            DiscrepancyView.State state) {

        /**
         * What clearing holds beyond what tender's records say it should once this is gone: the line's difference, or
         * for a MISSING capture the amount it never got back (negative), for a MISSING refund what it kept (positive).
         */
        long excess() {
            if (kind != DiscrepancyView.Kind.MISSING) {
                return difference;
            }
            return type == ItemType.CAPTURE ? Math.negateExact(amount) : amount;
        }
    }

    private static final String DISCREPANCY_COLUMNS = """
            id, kind, currency, file_id, line_number, type, provider_reference, payment_id, amount, difference, state,
            opened_at, closed_at, write_off_transfer_id""";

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
                        select type, provider_reference, payment_id, amount, currency, settled_by,
                            written_off_at is not null as written_off
                        from settlement_item where type = ? and provider_reference = ? for update
                        """)
                .params(type.name(), providerReference)
                .query((rs, row) -> new Item(
                        ItemType.valueOf(rs.getString("type")),
                        rs.getString("provider_reference"),
                        rs.getObject("payment_id", UUID.class),
                        rs.getLong("amount"),
                        rs.getString("currency"),
                        rs.getString("settled_by"),
                        rs.getBoolean("written_off")))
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
            long amount,
            long difference,
            Instant at) {
        jdbc.sql("""
                        insert into settlement_discrepancy (id, kind, currency, file_id, line_number, type,
                            provider_reference, payment_id, amount, difference, state, opened_at)
                        values (:id, :kind, :currency, :file, :line, :type, :reference, :payment, :amount, :difference,
                            'OPEN', :at)
                        """)
                .param("id", UUID.randomUUID())
                .param("kind", kind.name())
                .param("currency", currency)
                .param("file", fileId)
                .param("line", lineNumber)
                .param("type", type.name())
                .param("reference", providerReference)
                .param("payment", paymentId, Types.OTHER)
                .param("amount", amount)
                .param("difference", difference)
                .param("at", utc(at))
                .update();
    }

    /**
     * Opens a MISSING discrepancy for each capture or refund in {@code currency} recorded by {@code recordedBy} that no
     * file has settled, nor been written off, unless it has one open already. Returns how many it opened.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    int openMissing(String currency, Instant recordedBy, Instant at) {
        return jdbc.sql("""
                        insert into settlement_discrepancy (id, kind, currency, type, provider_reference, payment_id,
                            amount, difference, state, opened_at)
                        select gen_random_uuid(), 'MISSING', i.currency, i.type, i.provider_reference, i.payment_id,
                            i.amount, 0, 'OPEN', :at
                        from settlement_item i
                        where i.currency = :currency and i.settled_by is null and i.written_off_at is null
                            and i.recorded_at <= :by
                        on conflict do nothing
                        """)
                .param("currency", currency)
                .param("by", utc(recordedBy))
                .param("at", utc(at))
                .update();
    }

    /** Closes the open MISSING discrepancy of a capture or refund a late line has just settled, if it has one. */
    @Transactional(propagation = Propagation.MANDATORY)
    void resolveMissing(ItemType type, String providerReference, Instant at) {
        jdbc.sql("""
                        update settlement_discrepancy set state = 'RESOLVED', closed_at = ?
                        where kind = 'MISSING' and state = 'OPEN' and type = ? and provider_reference = ?
                        """).params(utc(at), type.name(), providerReference).update();
    }

    /** Open UNKNOWN lines in {@code currency} whose capture or refund tender has recorded since, and no file settled. */
    @Transactional(readOnly = true)
    List<LateItem> lateItems(String currency) {
        return jdbc.sql("""
                        select d.id, d.file_id, d.line_number, d.type, d.provider_reference, i.payment_id,
                            d.amount as line_amount, i.amount as item_amount
                        from settlement_discrepancy d
                        join settlement_item i on i.type = d.type and i.provider_reference = d.provider_reference
                        where d.currency = ? and d.kind = 'UNKNOWN' and d.state = 'OPEN' and i.currency = d.currency
                            and i.settled_by is null and i.written_off_at is null
                        order by d.opened_at
                        """)
                .param(currency)
                .query((rs, row) -> new LateItem(
                        rs.getObject("id", UUID.class),
                        rs.getString("file_id"),
                        rs.getInt("line_number"),
                        ItemType.valueOf(rs.getString("type")),
                        rs.getString("provider_reference"),
                        rs.getObject("payment_id", UUID.class),
                        rs.getLong("line_amount"),
                        rs.getLong("item_amount")))
                .list();
    }

    /** Closes an OPEN discrepancy that tender's records now explain; false if it is no longer open. */
    @Transactional(propagation = Propagation.MANDATORY)
    boolean resolve(UUID id, Instant at) {
        return jdbc.sql("""
                                update settlement_discrepancy set state = 'RESOLVED', closed_at = ?
                                where id = ? and state = 'OPEN'
                                """).params(utc(at), id).update() == 1;
    }

    @Transactional(readOnly = true)
    Optional<Discrepancy> discrepancy(UUID id) {
        return jdbc.sql("""
                        select id, kind, currency, type, provider_reference, amount, difference, state
                        from settlement_discrepancy where id = ?
                        """)
                .param(id)
                .query((rs, row) -> new Discrepancy(
                        rs.getObject("id", UUID.class),
                        DiscrepancyView.Kind.valueOf(rs.getString("kind")),
                        rs.getString("currency"),
                        ItemType.valueOf(rs.getString("type")),
                        rs.getString("provider_reference"),
                        rs.getLong("amount"),
                        rs.getLong("difference"),
                        DiscrepancyView.State.valueOf(rs.getString("state"))))
                .optional();
    }

    /** Moves an OPEN discrepancy to WRITING_OFF, leased to the caller until {@code until}; false if it is not OPEN. */
    @Transactional(propagation = Propagation.MANDATORY)
    boolean beginWriteOff(UUID id, Instant until) {
        return jdbc.sql("""
                                update settlement_discrepancy set state = 'WRITING_OFF', attempt_until = ?
                                where id = ? and state = 'OPEN'
                                """).params(utc(until), id).update() == 1;
    }

    /** Marks an unsettled capture or refund written off, so no file settles it after; false if it is closed already. */
    @Transactional(propagation = Propagation.MANDATORY)
    boolean writeOffItem(ItemType type, String providerReference, Instant at) {
        return jdbc.sql("""
                                update settlement_item set written_off_at = ?
                                where type = ? and provider_reference = ? and settled_by is null
                                    and written_off_at is null
                                """).params(utc(at), type.name(), providerReference).update() == 1;
    }

    /** Takes the lease on a write-off whose lease has run out; false if it is done or someone else holds it. */
    @Transactional
    boolean claimWriteOff(UUID id, Instant now, Instant until) {
        return jdbc.sql("""
                                update settlement_discrepancy set attempt_until = ?
                                where id = ? and state = 'WRITING_OFF' and attempt_until <= ?
                                """).params(utc(until), id, utc(now)).update() == 1;
    }

    /** Write-offs whose lease has run out by {@code now}, least recently attempted first. */
    @Transactional(readOnly = true)
    List<UUID> stalledWriteOffs(Instant now, int limit) {
        return jdbc.sql("""
                        select id from settlement_discrepancy where state = 'WRITING_OFF' and attempt_until <= ?
                        order by attempt_until limit ?
                        """)
                .params(utc(now), limit)
                .query((rs, row) -> rs.getObject("id", UUID.class))
                .list();
    }

    @Transactional
    void writtenOff(UUID id, UUID transferId, Instant at) {
        jdbc.sql("""
                        update settlement_discrepancy set state = 'WRITTEN_OFF', write_off_transfer_id = ?,
                            closed_at = ?
                        where id = ? and state = 'WRITING_OFF'
                        """).params(transferId, utc(at), id).update();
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
        return jdbc.sql("select " + DISCREPANCY_COLUMNS + """
                         from settlement_discrepancy where currency = ?
                        order by opened_at, file_id nulls last, line_number, provider_reference
                        """)
                .param(currency)
                .query(SettlementStore::discrepancyView)
                .list();
    }

    @Transactional(readOnly = true)
    Optional<DiscrepancyView> discrepancyView(UUID id) {
        return jdbc.sql("select " + DISCREPANCY_COLUMNS + " from settlement_discrepancy where id = ?")
                .param(id)
                .query(SettlementStore::discrepancyView)
                .optional();
    }

    @Transactional(readOnly = true)
    Unsettled unsettled(String currency) {
        return jdbc.sql("""
                        select coalesce(sum(amount) filter (where type = 'CAPTURE'), 0) as captured,
                            coalesce(sum(amount) filter (where type = 'REFUND'), 0) as refunded
                        from settlement_item where currency = ? and settled_by is null and written_off_at is null
                        """)
                .param(currency)
                .query((rs, row) -> new Unsettled(rs.getLong("captured"), rs.getLong("refunded")))
                .single();
    }

    /**
     * What open discrepancies leave in clearing beyond tender's records, before any write-off in flight has moved money.
     * A MISSING one leaves nothing while its capture or refund still counts as unsettled; once its write-off begins, the
     * item no longer does, and the discrepancy stands in for it until the transfer is recorded.
     */
    @Transactional(readOnly = true)
    long openDifference(String currency) {
        return jdbc.sql("""
                        select coalesce(sum(case
                            when kind <> 'MISSING' then difference
                            when state = 'WRITING_OFF' and type = 'CAPTURE' then -amount
                            when state = 'WRITING_OFF' then amount
                            else 0 end), 0)
                        from settlement_discrepancy where currency = ? and state in ('OPEN', 'WRITING_OFF')
                        """).param(currency).query(Long.class).single();
    }

    @Transactional(readOnly = true)
    int writeOffsInFlight(String currency) {
        return jdbc.sql("select count(*) from settlement_discrepancy where currency = ? and state = 'WRITING_OFF'")
                .param(currency)
                .query(Integer.class)
                .single();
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

    private static DiscrepancyView discrepancyView(ResultSet rs, int row) throws SQLException {
        int line = rs.getInt("line_number");
        @Nullable Integer lineNumber = rs.wasNull() ? null : line;
        OffsetDateTime closed = rs.getObject("closed_at", OffsetDateTime.class);
        return new DiscrepancyView(
                rs.getObject("id", UUID.class),
                DiscrepancyView.Kind.valueOf(rs.getString("kind")),
                rs.getString("currency"),
                rs.getString("file_id"),
                lineNumber,
                ItemType.valueOf(rs.getString("type")),
                rs.getString("provider_reference"),
                rs.getObject("payment_id", UUID.class),
                rs.getLong("amount"),
                rs.getLong("difference"),
                DiscrepancyView.State.valueOf(rs.getString("state")),
                instant(rs, "opened_at"),
                closed == null ? null : closed.toInstant(),
                rs.getObject("write_off_transfer_id", UUID.class));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
