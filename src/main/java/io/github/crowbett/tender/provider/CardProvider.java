package io.github.crowbett.tender.provider;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.retry.Retry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.dataformat.csv.CsvMapper;
import tools.jackson.dataformat.csv.CsvReadFeature;
import tools.jackson.dataformat.csv.CsvSchema;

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

    private static final CsvMapper CSV =
            CsvMapper.builder().enable(CsvReadFeature.EMPTY_STRING_AS_NULL).build();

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

    /** The settlement files the provider has cut for {@code currency}, oldest first, after {@code after} if given. */
    public List<ProviderSettlementFile> settlementFiles(String currency, @Nullable String after) {
        return call(() -> api.settlementFiles(currency, after));
    }

    /**
     * The file's lines, checked against its control totals. A file that does not add up to them (cut short, say) is no
     * answer yet, so the caller tries again later rather than import part of it.
     */
    public List<ProviderSettlementLine> settlementLines(ProviderSettlementFile file) {
        String csv = call(() -> api.settlementFile(file.id()));
        List<ProviderSettlementLine> lines;
        try {
            lines = CSV.readerFor(ProviderSettlementLine.class)
                    .with(CsvSchema.emptySchema().withHeader())
                    .<ProviderSettlementLine>readValues(csv)
                    .readAll();
        } catch (JacksonException e) {
            throw new ProviderUnavailableException(
                    "settlement file " + file.id() + " could not be read: " + e.getOriginalMessage(), e);
        }
        String mismatch = mismatch(file, lines);
        if (mismatch != null) {
            throw new ProviderUnavailableException(
                    "settlement file " + file.id() + " does not match its control totals: " + mismatch);
        }
        return lines;
    }

    /** What in {@code lines} disagrees with the file's control totals, or null if nothing does. */
    static @Nullable String mismatch(ProviderSettlementFile file, List<ProviderSettlementLine> lines) {
        long captured = 0;
        long refunded = 0;
        long fees = 0;
        for (ProviderSettlementLine line : lines) {
            if (!line.currency().equals(file.currency())) {
                return "a line in " + line.currency();
            }
            if (line.amount() <= 0
                    || line.fee() < 0
                    || (line.type() == ProviderSettlementLine.Type.REFUND) != (line.refundId() != null)) {
                return "a malformed line for authorisation " + line.authorizationId();
            }
            if (line.type() == ProviderSettlementLine.Type.CAPTURE) {
                captured = Math.addExact(captured, line.amount());
            } else {
                refunded = Math.addExact(refunded, line.amount());
            }
            fees = Math.addExact(fees, line.fee());
        }
        if (lines.size() != file.lines()) {
            return lines.size() + " lines, not " + file.lines();
        }
        if (captured != file.captured() || refunded != file.refunded() || fees != file.fees()) {
            return "captured " + captured + ", refunded " + refunded + " and fees " + fees + ", not " + file.captured()
                    + ", " + file.refunded() + " and " + file.fees();
        }
        if (file.net() != Math.subtractExact(Math.subtractExact(captured, refunded), fees)) {
            return "net " + file.net() + " is not captured less refunded less fees";
        }
        return null;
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
