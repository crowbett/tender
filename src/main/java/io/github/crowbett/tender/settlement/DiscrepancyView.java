package io.github.crowbett.tender.settlement;

import io.github.crowbett.tender.settlement.SettlementStore.ItemType;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A settlement line that did not match tender's records: one misstating a capture or refund's amount, repeating one
 * already settled, or naming one tender never made. {@code difference} is what it moved clearing beyond tender's records,
 * positive when the provider paid more than tender can account for.
 */
record DiscrepancyView(
        UUID id,
        Kind kind,
        String currency,
        String fileId,
        int lineNumber,
        ItemType type,
        String providerReference,
        @Nullable UUID paymentId,
        long difference,
        State state,
        Instant openedAt) {

    enum Kind {
        MISSTATED,
        DUPLICATE,
        UNKNOWN
    }

    enum State {
        OPEN
    }
}
