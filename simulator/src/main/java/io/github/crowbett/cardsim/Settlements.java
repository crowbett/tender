package io.github.crowbett.cardsim;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import io.github.crowbett.cardsim.Faults.SettlementFault;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.dataformat.csv.CsvMapper;
import tools.jackson.dataformat.csv.CsvSchema;
import tools.jackson.dataformat.csv.CsvWriteFeature;

/**
 * The provider's settlement: every capture and refund waits here until a settlement file for its currency is cut, which
 * pays the merchant the captures less refunds and the provider's fee. A capture's fee is {@code feeBasisPoints} of its
 * amount, rounded half up, plus {@code feeFixed}; refunds carry none. Files are kept and served by id, with control
 * totals, so the merchant can check a file it downloaded is the whole file.
 */
@Component
class Settlements {

    enum Type {
        CAPTURE,
        REFUND
    }

    /** One line of a settlement file, in minor units of {@code currency}. */
    @JsonPropertyOrder({"type", "authorizationId", "refundId", "reference", "amount", "fee", "currency", "occurredAt"})
    record Line(
            Type type,
            String authorizationId,
            @Nullable String refundId,
            String reference,
            long amount,
            long fee,
            String currency,
            Instant occurredAt) {}

    /** A file's control totals: {@code net} is what the provider pays, captured less refunded less fees. */
    record Summary(
            String id,
            String currency,
            Instant cutoffAt,
            int lines,
            long captured,
            long refunded,
            long fees,
            long net) {}

    private record Entry(String card, Line line) {}

    private record SettlementFile(Summary summary, List<Line> lines) {}

    private static final CsvMapper CSV =
            CsvMapper.builder().enable(CsvWriteFeature.STRICT_CHECK_FOR_QUOTING).build();
    private static final CsvSchema SCHEMA = CSV.schemaFor(Line.class).withHeader();

    private final List<Entry> unsettled = new ArrayList<>();
    private final Map<String, SettlementFile> files = new LinkedHashMap<>();
    private final Faults faults;
    private final CardsimProperties properties;
    private final Clock clock;

    Settlements(Faults faults, CardsimProperties properties, Clock clock) {
        this.faults = faults;
        this.properties = properties;
        this.clock = clock;
    }

    synchronized void captured(Processor.Authorization authorization, Instant at) {
        long amount = authorization.capturedAmount();
        unsettled.add(new Entry(
                authorization.card(),
                new Line(
                        Type.CAPTURE,
                        authorization.id(),
                        null,
                        authorization.reference(),
                        amount,
                        fee(amount),
                        authorization.currency(),
                        at)));
    }

    synchronized void refunded(Processor.Authorization authorization, Processor.Refund refund) {
        unsettled.add(new Entry(
                authorization.card(),
                new Line(
                        Type.REFUND,
                        authorization.id(),
                        refund.id(),
                        refund.reference(),
                        refund.amount(),
                        0,
                        authorization.currency(),
                        refund.createdAt())));
    }

    /**
     * Cuts a file of everything unsettled in {@code currency}, applying each card's settlement fault once: a line left
     * out waits for the next file, a misstated one is paid one minor unit more, a repeated one appears twice.
     */
    synchronized Summary cut(String currency) {
        List<Line> lines = new ArrayList<>();
        Map<String, @Nullable SettlementFault> taken = new HashMap<>();
        for (Iterator<Entry> it = unsettled.iterator(); it.hasNext(); ) {
            Entry entry = it.next();
            if (!entry.line().currency().equals(currency)) {
                continue;
            }
            if (!taken.containsKey(entry.card())) {
                taken.put(entry.card(), faults.takeSettlement(entry.card()));
            }
            SettlementFault fault = taken.get(entry.card());
            if (fault == SettlementFault.OMIT) {
                continue;
            }
            it.remove();
            Line line = entry.line();
            if (fault == SettlementFault.MISSTATE) {
                long amount = Math.addExact(line.amount(), 1);
                line = new Line(
                        line.type(),
                        line.authorizationId(),
                        line.refundId(),
                        line.reference(),
                        amount,
                        line.type() == Type.CAPTURE ? fee(amount) : 0,
                        line.currency(),
                        line.occurredAt());
            }
            lines.add(line);
            if (fault == SettlementFault.DUPLICATE) {
                lines.add(line);
            }
        }
        lines.sort(Comparator.comparing(Line::occurredAt));
        SettlementFile file =
                new SettlementFile(summarize("sf_" + UUID.randomUUID(), currency, lines), List.copyOf(lines));
        files.put(file.summary().id(), file);
        return file.summary();
    }

    /** Every file cut for {@code currency}, oldest first. */
    synchronized List<Summary> files(String currency) {
        return files.values().stream()
                .map(SettlementFile::summary)
                .filter(s -> s.currency().equals(currency))
                .toList();
    }

    /** The file as CSV, with a header row. */
    synchronized Optional<String> csv(String id) {
        return Optional.ofNullable(files.get(id)).map(file -> CSV.writer(SCHEMA).writeValueAsString(file.lines()));
    }

    /** The provider's fee for capturing {@code amount}: basis points rounded half up, plus the fixed part. */
    long fee(long amount) {
        long scaled = Math.multiplyExact(amount, properties.feeBasisPoints());
        return Math.addExact(Math.addExact(scaled, 5_000) / 10_000, properties.feeFixed());
    }

    private Summary summarize(String id, String currency, List<Line> lines) {
        long captured = 0;
        long refunded = 0;
        long fees = 0;
        for (Line line : lines) {
            if (line.type() == Type.CAPTURE) {
                captured = Math.addExact(captured, line.amount());
            } else {
                refunded = Math.addExact(refunded, line.amount());
            }
            fees = Math.addExact(fees, line.fee());
        }
        long net = Math.subtractExact(Math.subtractExact(captured, refunded), fees);
        return new Summary(id, currency, clock.instant(), lines.size(), captured, refunded, fees, net);
    }
}
