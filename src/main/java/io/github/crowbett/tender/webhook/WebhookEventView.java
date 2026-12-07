package io.github.crowbett.tender.webhook;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A webhook event as the merchant sees it: PENDING (with when it is next tried), DELIVERED or FAILED, and every
 * attempt made to deliver it.
 */
record WebhookEventView(
        UUID id,
        String type,
        String status,
        @Nullable Instant nextAttemptAt,
        @Nullable Instant deliveredAt,
        Instant createdAt,
        List<AttemptView> attempts) {

    /** One attempt: the endpoint's status code, or why it gave none (a refused connection, a timeout). */
    record AttemptView(
            Instant at,
            long durationMillis,
            @Nullable Integer statusCode,
            @Nullable String error) {}
}
