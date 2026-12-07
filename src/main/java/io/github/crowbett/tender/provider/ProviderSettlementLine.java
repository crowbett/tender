package io.github.crowbett.tender.provider;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * One line of a settlement file: a capture of the authorisation {@code authorizationId}, or the refund {@code
 * refundId} of it, with the provider's fee for it.
 */
public record ProviderSettlementLine(
        Type type,
        String authorizationId,
        @Nullable String refundId,
        String reference,
        long amount,
        long fee,
        String currency,
        Instant occurredAt) {

    public enum Type {
        CAPTURE,
        REFUND
    }
}
