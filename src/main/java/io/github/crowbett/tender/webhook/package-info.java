/**
 * Merchant webhooks. Each payment event for a merchant with an endpoint is written to an outbox in the transaction
 * that changed the payment, then delivered by a dispatcher: signed with HMAC-SHA256 and a timestamp, retried with
 * exponential backoff until the endpoint answers 2xx, every attempt recorded, and replayable on request. Delivery is at
 * least once: a merchant deduplicates by the event's id.
 */
@NullMarked
package io.github.crowbett.tender.webhook;

import org.jspecify.annotations.NullMarked;
