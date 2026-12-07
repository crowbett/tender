package io.github.crowbett.tender.payment;

import java.util.Set;

/**
 * Where a payment is in its life. AUTHORIZING lasts until settle answers the hold; the others are what settle said or
 * what the merchant did with the hold. Postgres enforces the same edges.
 */
public enum PaymentStatus {
    AUTHORIZING,
    AUTHORIZED,
    DECLINED,
    CAPTURED,
    VOIDED,
    EXPIRED;

    /** The states this one may move to. */
    Set<PaymentStatus> next() {
        return switch (this) {
            case AUTHORIZING -> Set.of(AUTHORIZED, DECLINED);
            case AUTHORIZED -> Set.of(CAPTURED, VOIDED, EXPIRED);
            case DECLINED, CAPTURED, VOIDED, EXPIRED -> Set.of();
        };
    }

    boolean canMoveTo(PaymentStatus next) {
        return next().contains(next);
    }
}
