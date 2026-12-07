/**
 * The card provider, reached over its HTTP API with an API key. Every call that acts takes an idempotency key and is
 * retried with backoff while its outcome is unknown, behind a circuit breaker that stops calling a provider that keeps
 * failing. {@link io.github.crowbett.tender.provider.CardProvider} is the module's API.
 */
@NullMarked
package io.github.crowbett.tender.provider;

import org.jspecify.annotations.NullMarked;
