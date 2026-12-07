package io.github.crowbett.tender.payment;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A payment as the API returns it, in minor units of {@code currency}; {@code customerId} only for a wallet. */
public record PaymentView(
        UUID id,
        UUID merchantId,
        PaymentMethod method,
        @Nullable UUID customerId,
        long amount,
        String currency,
        PaymentStatus status,
        long capturedAmount,
        long refundedAmount,
        @Nullable String declineReason,
        @Nullable Instant expiresAt,
        Instant createdAt,
        Instant updatedAt) {}
