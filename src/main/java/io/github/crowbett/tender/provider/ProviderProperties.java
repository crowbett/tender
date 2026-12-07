package io.github.crowbett.tender.provider;

import java.net.URI;
import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How tender reaches the card provider.
 *
 * @param baseUrl the provider's API
 * @param apiKey tender's key with the provider
 * @param callbackSecret the key the provider signs its callbacks with
 * @param callbackUrl where the provider should send callbacks; none are asked for if unset
 * @param callbackTolerance how far a callback's signed timestamp may be from now, which bounds how long a captured
 *     callback could be replayed
 * @param attempts how many times one call is tried while its outcome is unknown
 * @param backoff the wait before the second try, doubling for each try after it
 * @param breakerFailureRate the percentage of failed calls, over the last {@code breakerWindow}, that opens the breaker
 * @param breakerWindow how many recent calls the breaker judges
 * @param breakerMinimumCalls how many calls the breaker needs before it judges at all
 * @param breakerOpenFor how long an open breaker refuses calls before letting a few through to test the provider
 */
@ConfigurationProperties("tender.provider")
record ProviderProperties(
        URI baseUrl,
        String apiKey,
        String callbackSecret,
        @Nullable URI callbackUrl,
        @DefaultValue("5m") Duration callbackTolerance,
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("5s") Duration readTimeout,
        @DefaultValue("3") int attempts,
        @DefaultValue("200ms") Duration backoff,
        @DefaultValue("50") float breakerFailureRate,
        @DefaultValue("20") int breakerWindow,
        @DefaultValue("10") int breakerMinimumCalls,
        @DefaultValue("30s") Duration breakerOpenFor) {}
