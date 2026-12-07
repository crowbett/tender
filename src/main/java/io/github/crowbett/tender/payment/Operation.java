package io.github.crowbett.tender.payment;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One settle call a payment needs, recorded before it is made. {@code settleKey} is the idempotency key settle sees,
 * derived from the merchant's key, so repeating a PENDING operation repeats the same call.
 */
record Operation(
        UUID id,
        UUID paymentId,
        UUID merchantId,
        Kind kind,
        long amount,
        String settleKey,
        State state,
        String idempotencyKey,
        String requestHash,
        @Nullable UUID settleTransferId,
        @Nullable String failure,
        Instant createdAt) {

    enum Kind {
        AUTHORIZE,
        CAPTURE,
        VOID,
        REFUND
    }

    enum State {
        PENDING,
        SUCCEEDED,
        FAILED
    }

    boolean isPending() {
        return state == State.PENDING;
    }
}
