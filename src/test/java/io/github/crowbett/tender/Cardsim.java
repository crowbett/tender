package io.github.crowbett.tender;

import java.util.Map;
import java.util.UUID;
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

    private final RestClient sim;

    Cardsim(String baseUrl) {
        this.sim = RestClient.builder().baseUrl(baseUrl).build();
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
