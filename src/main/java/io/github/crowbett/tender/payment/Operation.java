package io.github.crowbett.tender.payment;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One step a payment needs, recorded before its calls are made. {@code settleKey} is the idempotency key settle and the
 * card provider both see, derived from the merchant's key, so repeating a PENDING operation repeats the same calls.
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
        @Nullable String providerReference,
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
