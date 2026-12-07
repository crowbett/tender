package io.github.crowbett.tender.settlement;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A settlement file tender imported, in minor units of {@code currency}: its control totals, how many of its lines
 * matched tender's records, and the settle transfers that posted it (net from the network, fees from the fees account).
 */
record SettlementFileView(
        String id,
        String currency,
        Instant cutoffAt,
        int lines,
        int matched,
        int discrepancies,
        long captured,
        long refunded,
        long fees,
        long net,
        State state,
        @Nullable UUID networkTransferId,
        @Nullable UUID feeTransferId,
        Instant importedAt,
        @Nullable Instant postedAt) {

    enum State {
        POSTING,
        POSTED
    }
}
