package io.github.crowbett.tender.settle;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A transfer in settle: {@code type} is IMMEDIATE, PENDING (a hold, with {@code expiresAt}), or the POST or VOID that
 * resolved the pending transfer {@code pendingId}.
 */
public record SettleTransfer(
        UUID id,
        String type,
        long amount,
        String currency,
        Instant createdAt,
        @Nullable UUID pendingId,
        @Nullable Instant expiresAt) {}
