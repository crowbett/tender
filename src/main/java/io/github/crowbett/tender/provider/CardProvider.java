package io.github.crowbett.tender.provider;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.retry.Retry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

/**
 * Tender's view of the card provider. Calls that act take an idempotency key, so a repeat replays the first answer;
 * lookups by tender's reference tell a caller that got no answer what the provider did.
 *
 * <p>Every call is retried with backoff while its outcome is unknown, inside a circuit breaker. Throws {@link
 * ProviderRejectedException} for a definite refusal and {@link ProviderUnavailableException} once the tries are spent
 * or the breaker is open.
 */
@Component
public class CardProvider {

    private final ProviderApi api;
    private final ProviderProperties properties;
    private final CircuitBreaker breaker;
    private final Retry retry;

    CardProvider(ProviderApi api, ProviderProperties properties, CircuitBreaker breaker, Retry retry) {
        this.api = api;
        this.properties = properties;
        this.breaker = breaker;
        this.retry = retry;
    }

    /** Asks the card's issuer to hold {@code amount}; {@code reference} finds the result later. */
    public ProviderAuthorization authorize(String key, String reference, String card, long amount, String currency) {
        String callbackUrl = properties.callbackUrl() == null
                ? null
                : properties.callbackUrl().toString();
        return call(
                () -> api.authorize(key, new ProviderApi.Authorize(reference, card, amount, currency, callbackUrl)));
    }

    /** Takes {@code amount}, at most what was authorised, and releases the rest. */
    public ProviderAuthorization capture(String key, String authorizationId, long amount) {
        return call(() -> api.capture(key, authorizationId, new ProviderApi.Capture(amount)));
    }

    public ProviderAuthorization voidAuthorization(String key, String authorizationId) {
        return call(() -> api.voidAuthorization(key, authorizationId));
    }

    public ProviderRefund refund(String key, String authorizationId, String reference, long amount) {
        return call(() -> api.refund(key, authorizationId, new ProviderApi.Refund(reference, amount)));
    }

    /** The longest one call can take before it gives up: every try timing out, with the backoff between them. */
    public Duration longestCall() {
        Duration perTry = properties.connectTimeout().plus(properties.readTimeout());
        Duration total = perTry.multipliedBy(properties.attempts());
        Duration wait = properties.backoff();
        for (int i = 1; i < properties.attempts(); i++) {
            total = total.plus(wait);
            wait = wait.multipliedBy(2);
        }
        return total;
    }

    public ProviderAuthorization authorization(String id) {
        return call(() -> api.authorization(id));
    }

    /** The authorisation made for {@code reference}, if the provider ever made one. */
    public Optional<ProviderAuthorization> findAuthorization(String reference) {
        List<ProviderAuthorization> found = call(() -> api.authorizations(reference));
        return found.stream().findFirst();
    }

    /** The refund made for {@code reference}, if the provider ever made one. */
    public Optional<ProviderRefund> findRefund(String reference) {
        List<ProviderRefund> found = call(() -> api.refunds(reference));
        return found.stream().findFirst();
    }

    private <T> T call(Supplier<T> request) {
        Supplier<T> attempt = () -> {
            try {
                return request.get();
            } catch (ResourceAccessException e) {
                throw new ProviderUnavailableException("the provider could not be reached: " + e.getMessage(), e);
            } catch (RestClientException e) {
                throw new ProviderUnavailableException("the provider's answer could not be read: " + e.getMessage(), e);
            }
        };
        try {
            return Retry.decorateSupplier(retry, CircuitBreaker.decorateSupplier(breaker, attempt))
                    .get();
        } catch (CallNotPermittedException e) {
            throw new ProviderUnavailableException("the provider's circuit breaker is open", e);
        }
    }
}
