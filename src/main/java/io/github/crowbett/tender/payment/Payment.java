package io.github.crowbett.tender.payment;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A payment as stored, including what it rests on once authorised: a settle hold for a wallet payment, the provider's
 * authorisation for a card payment.
 */
record Payment(
        UUID id,
        UUID merchantId,
        PaymentMethod method,
        @Nullable UUID customerId,
        @Nullable String cardToken,
        long amount,
        String currency,
        PaymentStatus status,
        long timeoutSeconds,
        @Nullable UUID settlePendingId,
        @Nullable String providerAuthorizationId,
        @Nullable Instant expiresAt,
        @Nullable String declineReason,
        long capturedAmount,
        long refundedAmount,
        Instant createdAt,
        Instant updatedAt) {

    /** The settle hold behind an authorised wallet payment. */
    UUID hold() {
        if (settlePendingId == null) {
            throw new IllegalStateException("payment " + id + " has no hold");
        }
        return settlePendingId;
    }

    /** The provider's authorisation behind an authorised card payment. */
    String authorization() {
        if (providerAuthorizationId == null) {
            throw new IllegalStateException("payment " + id + " has no card authorisation");
        }
        return providerAuthorizationId;
    }

    /** The wallet paying a wallet payment. */
    UUID customer() {
        if (customerId == null) {
            throw new IllegalStateException("payment " + id + " is not paid from a wallet");
        }
        return customerId;
    }

    /** The provider's token for the card paying a card payment. */
    String card() {
        if (cardToken == null) {
            throw new IllegalStateException("payment " + id + " is not paid by card");
        }
        return cardToken;
    }

    PaymentView toView() {
        return new PaymentView(
                id,
                merchantId,
                method,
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
