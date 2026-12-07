package io.github.crowbett.tender.settlement;

import io.github.crowbett.tender.settlement.SettlementStore.ItemType;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Something settlement files and tender's records disagree on: a line misstating a capture or refund's amount, repeating
 * one already settled or written off, or naming one tender never made; or a capture or refund that no file has settled
 * by the grace period (MISSING, with no line). {@code amount} is what the line, or the missing capture or refund, says;
 * {@code difference} is what a line moved clearing beyond tender's records, positive when the provider paid more than
 * tender can account for, and zero for MISSING.
 *
 * <p>A late line settling a MISSING capture, or tender recording the capture an UNKNOWN line named, RESOLVES it; anything
 * else an operator writes off to the adjustments account in settle: WRITING_OFF until the transfer is recorded, then
 * WRITTEN_OFF.
 */
record DiscrepancyView(
        UUID id,
        Kind kind,
        String currency,
        @Nullable String fileId,
        @Nullable Integer lineNumber,
        ItemType type,
        String providerReference,
        @Nullable UUID paymentId,
        long amount,
        long difference,
        State state,
        Instant openedAt,
        @Nullable Instant closedAt,
        @Nullable UUID writeOffTransferId) {

    enum Kind {
        MISSTATED,
        DUPLICATE,
        UNKNOWN,
        MISSING
    }

    enum State {
        OPEN,
        WRITING_OFF,
        WRITTEN_OFF,
        RESOLVED
    }
}
