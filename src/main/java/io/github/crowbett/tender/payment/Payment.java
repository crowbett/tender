package io.github.crowbett.tender.payment;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A payment as stored, including the settle hold it rests on once authorised. */
record Payment(
        UUID id,
        UUID merchantId,
        UUID customerId,
        long amount,
        String currency,
        PaymentStatus status,
        long timeoutSeconds,
        @Nullable UUID settlePendingId,
        @Nullable Instant expiresAt,
        @Nullable String declineReason,
        long capturedAmount,
        long refundedAmount,
        Instant createdAt,
        Instant updatedAt) {

    /** The settle hold behind an authorised payment. */
    UUID hold() {
        if (settlePendingId == null) {
            throw new IllegalStateException("payment " + id + " has no hold");
        }
        return settlePendingId;
    }

    PaymentView toView() {
        return new PaymentView(
                id,
                merchantId,
                customerId,
                amount,
                currency,
                status,
                capturedAmount,
                refundedAmount,
                declineReason,
                expiresAt,
                createdAt,
                updatedAt);
    }
}
