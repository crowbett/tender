package io.github.crowbett.tender.provider;

import java.time.Instant;

/**
 * A settlement file as the provider lists it, with its control totals in minor units of {@code currency}: the provider
 * pays {@code net}, which is {@code captured} less {@code refunded} less {@code fees}.
 */
public record ProviderSettlementFile(
        String id, String currency, Instant cutoffAt, int lines, long captured, long refunded, long fees, long net) {}
