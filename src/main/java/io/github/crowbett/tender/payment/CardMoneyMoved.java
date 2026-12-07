package io.github.crowbett.tender.payment;

import java.time.Instant;
import java.util.UUID;

/**
 * A card capture or refund whose money has moved in settle, between clearing and the merchant. Published in the
 * transaction that records it, so a listener's write commits with it. The provider's settlement file lists it later by
 * {@code providerReference}: the authorisation id for a capture, the provider's refund id for a refund.
 */
public record CardMoneyMoved(
        Type type,
        String providerReference,
        UUID paymentId,
        UUID merchantId,
        long amount,
        String currency,
        Instant occurredAt) {

    public enum Type {
        CAPTURE,
        REFUND
    }
}
