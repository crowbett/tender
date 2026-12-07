package io.github.crowbett.tender.payout;

import java.time.Instant;
import java.util.UUID;

/**
 * A payout reached the merchant's payouts account in settle, published inside the transaction that records it, so a
 * listener that writes it down commits or rolls back with it.
 *
 * @param type {@code payout.paid}
 */
public record PayoutEvent(UUID id, String type, UUID merchantId, PayoutView payout, Instant occurredAt) {

    static PayoutEvent paid(PayoutView payout, Instant at) {
        return new PayoutEvent(UUID.randomUUID(), "payout.paid", payout.merchantId(), payout, at);
    }
}
