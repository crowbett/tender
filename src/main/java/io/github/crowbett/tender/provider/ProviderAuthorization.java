package io.github.crowbett.tender.provider;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** An authorisation as the provider reports it, in minor units of {@code currency}. */
public record ProviderAuthorization(
        String id,
        String reference,
        ProviderStatus status,
        long amount,
        String currency,
        long capturedAmount,
        long refundedAmount,
        @Nullable String declineCode,
        Instant expiresAt) {}
