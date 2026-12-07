package io.github.crowbett.tender.provider;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * The provider client: a {@link ProviderApi} proxy with timeouts and the API key, plus the retry and circuit breaker
 * every call goes through.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ProviderProperties.class)
class ProviderClientConfiguration {

    @Bean
    ProviderApi providerApi(RestClient.Builder builder, ProviderProperties properties, JsonMapper json) {
        ProviderErrors errors = new ProviderErrors(json);
        RestClient client = builder.baseUrl(properties.baseUrl().toString())
                .requestFactory(ClientHttpRequestFactoryBuilder.jdk()
                        .build(HttpClientSettings.defaults()
                                .withTimeouts(properties.connectTimeout(), properties.readTimeout())))
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.apiKey())
                .defaultStatusHandler(HttpStatusCode::isError, errors::raise)
                .build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(client))
                .build()
                .createClient(ProviderApi.class);
    }

    /**
     * Opens when too many recent calls had no answer, then refuses calls without trying until {@code breakerOpenFor}
     * has passed. A refusal is an answer, so it never counts against the provider.
     */
    @Bean
    CircuitBreaker providerCircuitBreaker(ProviderProperties properties) {
        return CircuitBreaker.of(
                "provider",
                CircuitBreakerConfig.custom()
                        .failureRateThreshold(properties.breakerFailureRate())
                        .slidingWindowSize(properties.breakerWindow())
                        .minimumNumberOfCalls(properties.breakerMinimumCalls())
                        .waitDurationInOpenState(properties.breakerOpenFor())
                        .permittedNumberOfCallsInHalfOpenState(3)
                        .recordExceptions(ProviderUnavailableException.class)
                        .ignoreExceptions(ProviderRejectedException.class)
                        .build());
    }

    /**
     * Repeats a call whose outcome is unknown, with exponential backoff. Safe because every call that acts carries an
     * idempotency key. A refusal, or an open breaker, is not retried.
     */
    @Bean
    Retry providerRetry(ProviderProperties properties) {
        return Retry.of(
                "provider",
                RetryConfig.custom()
                        .maxAttempts(properties.attempts())
                        .intervalFunction(IntervalFunction.ofExponentialBackoff(properties.backoff(), 2.0))
                        .retryExceptions(ProviderUnavailableException.class)
                        .ignoreExceptions(ProviderRejectedException.class, CallNotPermittedException.class)
                        .build());
    }
}
