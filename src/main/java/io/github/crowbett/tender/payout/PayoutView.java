package io.github.crowbett.tender.payout;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A payout as merchants and webhooks see it. PENDING until settle answers its transfer; PAID with the transfer's id; or
 * FAILED with settle's reason, when the money was spent first (a refund, say), after which the next run pays out again.
 */
public record PayoutView(
        UUID id,
        UUID merchantId,
        String currency,
        LocalDate payoutDate,
        long amount,
        Status status,
        @Nullable UUID settleTransferId,
        @Nullable String failure,
        Instant createdAt,
        @Nullable Instant completedAt) {

    public enum Status {
        PENDING,
        PAID,
        FAILED
    }
}
