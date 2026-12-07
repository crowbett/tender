package io.github.crowbett.tender.payment;

import java.time.Instant;
import java.util.UUID;

/** A refund of a captured payment; PENDING until settle has moved the money back to the customer. */
public record RefundView(UUID id, UUID paymentId, long amount, Status status, Instant createdAt) {

    public enum Status {
        PENDING,
        SUCCEEDED,
        FAILED
    }
}
