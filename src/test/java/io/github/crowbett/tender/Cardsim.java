package io.github.crowbett.tender;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/**
 * Drives the card provider simulator's control API: which cards to make fail, and what each card was asked to do. Every
 * test uses its own cards, so faults and counts never leak between tests.
 */
public final class Cardsim {

    /** The provider's operations, as the simulator names them. */
    public enum Operation {
        AUTHORIZE,
        CAPTURE,
        VOID,
        REFUND,
        QUERY
    }

    /**
     * How a faulty call fails: answers 503, refuses with a 422, answers late, or acts and then times out before
     * answering.
     */
    public enum Mode {
        FAIL,
        REJECT,
        SLOW,
        TIMEOUT_AFTER_ACTING
    }

    /** What a card was asked to do: requests received per operation, and authorisations and refunds made. */
    public record Activity(Map<Operation, Integer> requests, long authorizations, long refunds) {

        public int requests(Operation operation) {
            return requests.getOrDefault(operation, 0);
        }
    }

    /** What goes wrong with a card's lines in the next settlement file: left out, misstated by one, or repeated. */
    public enum SettlementFault {
        OMIT,
        MISSTATE,
        DUPLICATE
    }

    /** A settlement file the simulator cut, with its control totals. */
    public record SettlementFile(
            String id,
            String currency,
            Instant cutoffAt,
            int lines,
            long captured,
            long refunded,
            long fees,
            long net) {}

    private record Authorization(String id) {}

    private final RestClient sim;
    private final RestClient merchantApi;

    Cardsim(String baseUrl) {
        this.sim = RestClient.builder().baseUrl(baseUrl).build();
        this.merchantApi = RestClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + TestcontainersConfiguration.PROVIDER_API_KEY)
                .build();
    }

    /** Cuts a settlement file of everything unsettled in {@code currency}, as the provider does each day. */
    public SettlementFile settle(String currency) {
        SettlementFile file = sim.post()
                .uri("/sim/settlements?currency={currency}", currency)
                .retrieve()
                .body(SettlementFile.class);
        if (file == null) {
            throw new IllegalStateException("the simulator cut no settlement file in " + currency);
        }
        return file;
    }

    /** Makes the card's lines in the next settlement file for their currency go wrong as {@code fault} says. */
    public void settlementFault(String card, SettlementFault fault) {
        sim.put()
                .uri("/sim/cards/{card}/settlement-fault", card)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("fault", fault))
                .retrieve()
                .toBodilessEntity();
    }

    /**
     * Authorises and captures {@code amount} at the provider directly, as another system using the same merchant
     * account would, so tender has no record of it. Returns the authorisation id.
     */
    public String captureElsewhere(String card, long amount, String currency) {
        Authorization authorization = merchantApi
                .post()
                .uri("/v1/authorizations")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of(
                        "reference", "elsewhere-" + UUID.randomUUID(),
                        "card", card,
                        "amount", amount,
                        "currency", currency))
                .retrieve()
                .body(Authorization.class);
        if (authorization == null) {
            throw new IllegalStateException("the simulator made no authorisation");
        }
        merchantApi
                .post()
                .uri("/v1/authorizations/{id}/captures", authorization.id())
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of())
                .retrieve()
                .toBodilessEntity();
        return authorization.id();
    }

    /** A card the simulator approves. */
    public static String newCard() {
        return "tok_" + UUID.randomUUID().toString().replace("-", "");
    }

    /** A card the issuer declines. */
    public static String decliningCard() {
        return "tok_decline_" + UUID.randomUUID().toString().replace("-", "");
    }

    /** Makes the next {@code times} calls of {@code operation} for {@code card} fail as {@code mode} says. */
    public void fault(String card, Operation operation, Mode mode, long delayMillis, int times) {
        sim.post()
                .uri("/sim/cards/{card}/faults", card)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("operation", operation, "mode", mode, "delayMillis", delayMillis, "times", times))
                .retrieve()
                .toBodilessEntity();
    }

    public Activity activity(String card) {
        Activity activity = sim.get().uri("/sim/cards/{card}", card).retrieve().body(Activity.class);
        if (activity == null) {
            throw new IllegalStateException("the simulator returned no activity for " + card);
        }
        return activity;
    }

    /** Expires an authorisation now, as an issuer does when its hold runs out. */
    public void expire(String authorizationId) {
        sim.post()
                .uri("/sim/authorizations/{id}/expire", authorizationId)
                .retrieve()
                .toBodilessEntity();
    }
}
