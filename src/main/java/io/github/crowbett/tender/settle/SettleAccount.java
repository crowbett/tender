package io.github.crowbett.tender.settle;

import java.util.UUID;

/** An account in settle, in minor units of {@code currency}; {@code availableBalance} excludes held money. */
public record SettleAccount(
        UUID id, String currency, long balance, long pendingDebits, long pendingCredits, long availableBalance) {}
