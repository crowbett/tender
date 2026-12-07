package io.github.crowbett.tender.merchant;

import java.time.Instant;
import java.util.UUID;

/** A merchant or wallet customer and the settle account that holds its money. */
public record Party(UUID id, String name, String currency, UUID settleAccountId, Instant createdAt) {}
