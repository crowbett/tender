package io.github.crowbett.tender.payment;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Something that happened to a payment, published inside the transaction that made the change, so a listener that
 * writes it down commits or rolls back with it. A payment event carries the payment as it now stands; a refund event
 * carries the refund, and the payment's totals are one request away.
 *
 * @param type {@code payment.} plus the payment's new status ({@code payment.authorized}, {@code payment.captured},
 *     ...), or {@code refund.succeeded} or {@code refund.failed}
 */
public record PaymentEvent(
        UUID id,
        String type,
        UUID merchantId,
        @Nullable PaymentView payment,
        @Nullable RefundView refund,
        Instant occurredAt) {

    static PaymentEvent of(PaymentView payment, Instant at) {
        return new PaymentEvent(
                UUID.randomUUID(), "payment." + lower(payment.status()), payment.merchantId(), payment, null, at);
    }

    static PaymentEvent of(UUID merchantId, RefundView refund, Instant at) {
        return new PaymentEvent(UUID.randomUUID(), "refund." + lower(refund.status()), merchantId, null, refund, at);
    }

    private static String lower(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
