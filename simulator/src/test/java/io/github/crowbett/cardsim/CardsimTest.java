package io.github.crowbett.cardsim;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"cardsim.api-key=test-key", "cardsim.callback-secret=test-secret"})
@Import(CardsimTest.Receiver.class)
class CardsimTest {

    /** Stands in for the merchant: records every callback it receives, with its signature header. */
    @TestConfiguration
    @RestController
    static class Receiver {
        record Received(String body, String signature) {}

        final List<Received> received = new CopyOnWriteArrayList<>();

        @PostMapping("/test-callbacks")
        void receive(@RequestBody String body, @RequestHeader(Signatures.HEADER) String signature) {
            received.add(new Received(body, signature));
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    Receiver receiver;

    @Autowired
    JsonMapper json;

    private RestClient client() {
        return RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultHeader("Authorization", "Bearer test-key")
                .defaultStatusHandler(HttpStatusCode::isError, (request, response) -> {})
                .build();
    }

    private ResponseEntity<JsonNode> post(String path, String key, Map<String, ?> body) {
        return client().post()
                .uri(path)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .toEntity(JsonNode.class);
    }

    private ResponseEntity<JsonNode> authorize(String key, String card, long amount, @Nullable String callbackUrl) {
        Map<String, Object> body = new java.util.HashMap<>(
                Map.of("reference", "ref-" + key, "card", card, "amount", amount, "currency", "USD"));
        if (callbackUrl != null) {
            body.put("callbackUrl", callbackUrl);
        }
        return post("/v1/authorizations", key, body);
    }

    private static String card() {
        return "tok_ok_" + UUID.randomUUID();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    @Test
    void approvesCardsAndDeclinesTheDeclineTokens() {
        assertThat(authorize(key(), card(), 1_000, null).getBody().get("status").asString())
                .isEqualTo("AUTHORIZED");
        ResponseEntity<JsonNode> declined = authorize(key(), "tok_decline_" + UUID.randomUUID(), 1_000, null);
        assertThat(declined.getBody().get("status").asString()).isEqualTo("DECLINED");
        assertThat(declined.getBody().get("declineCode").asString()).isEqualTo("card_declined");
    }

    @Test
    void aRepeatedKeyReplaysAndAReusedKeyIsRefused() {
        String key = key();
        String card = card();
        ResponseEntity<JsonNode> first = authorize(key, card, 1_000, null);
        ResponseEntity<JsonNode> again = authorize(key, card, 1_000, null);
        ResponseEntity<JsonNode> reused = authorize(key, card, 2_000, null);

        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(again.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(again.getBody().get("id")).isEqualTo(first.getBody().get("id"));
        assertThat(reused.getStatusCode().value()).isEqualTo(422);
        assertThat(activity(card).get("authorizations").asLong()).isEqualTo(1);
    }

    @Test
    void capturesInPartAndRefundsNoMoreThanCaptured() {
        String id = authorize(key(), card(), 1_000, null).getBody().get("id").asString();

        assertThat(post("/v1/authorizations/" + id + "/captures", key(), Map.of("amount", 1_001))
                        .getStatusCode()
                        .value())
                .isEqualTo(422);
        JsonNode captured = post("/v1/authorizations/" + id + "/captures", key(), Map.of("amount", 600))
                .getBody();
        assertThat(captured.get("status").asString()).isEqualTo("CAPTURED");
        assertThat(captured.get("capturedAmount").asLong()).isEqualTo(600);
        assertThat(post("/v1/authorizations/" + id + "/refunds", key(), Map.of("reference", "r1", "amount", 500))
                        .getStatusCode()
                        .value())
                .isEqualTo(201);
        assertThat(post("/v1/authorizations/" + id + "/refunds", key(), Map.of("reference", "r2", "amount", 101))
                        .getStatusCode()
                        .value())
                .isEqualTo(422);
    }

    @Test
    void aFailingCardIsRefusedWithoutActingAndATimingOutOneActsFirst() {
        String failing = card();
        fault(failing, "AUTHORIZE", "FAIL", 0);
        assertThat(authorize(key(), failing, 1_000, null).getStatusCode().value())
                .isEqualTo(503);
        assertThat(activity(failing).get("authorizations").asLong()).isZero();

        String slow = card();
        fault(slow, "AUTHORIZE", "TIMEOUT_AFTER_ACTING", 300);
        long started = System.nanoTime();
        String key = key();
        ResponseEntity<JsonNode> answer = authorize(key, slow, 1_000, null);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        assertThat(answer.getStatusCode().value()).isEqualTo(201);
        assertThat(client().get()
                        .uri("/v1/authorizations?reference={ref}", "ref-" + key)
                        .retrieve()
                        .body(JsonNode.class)
                        .size())
                .isEqualTo(1);
        assertThat(activity(slow).get("requests").get("AUTHORIZE").asInt()).isEqualTo(1);
    }

    @Test
    void aRefusalIsRepeatedForItsKeyButAFailureIsNot() {
        String card = card();
        String id = authorize(key(), card, 1_000, null).getBody().get("id").asString();
        post("/v1/authorizations/" + id + "/captures", key(), Map.of());
        String refused = key();
        String failed = key();
        Map<String, Object> refund = Map.of("reference", "r1", "amount", 100);

        fault(card, "REFUND", "REJECT", 0);
        assertThat(post("/v1/authorizations/" + id + "/refunds", refused, refund)
                        .getStatusCode()
                        .value())
                .isEqualTo(422);
        assertThat(post("/v1/authorizations/" + id + "/refunds", refused, refund)
                        .getStatusCode()
                        .value())
                .isEqualTo(422);
        fault(card, "REFUND", "FAIL", 0);
        assertThat(post("/v1/authorizations/" + id + "/refunds", failed, refund)
                        .getStatusCode()
                        .value())
                .isEqualTo(503);
        assertThat(post("/v1/authorizations/" + id + "/refunds", failed, refund)
                        .getStatusCode()
                        .value())
                .isEqualTo(201);
        assertThat(activity(card).get("refunds").asLong()).isEqualTo(1);
    }

    @Test
    void aCardNeverSeenHasNoActivity() {
        JsonNode activity = activity(card());

        assertThat(activity.get("requests").isEmpty()).isTrue();
        assertThat(activity.get("authorizations").asLong()).isZero();
        assertThat(activity.get("refunds").asLong()).isZero();
    }

    @Test
    void theMerchantApiNeedsTheKey() {
        int status = RestClient.create("http://localhost:" + port)
                .get()
                .uri("/v1/authorizations?reference=x")
                .exchange((request, response) -> response.getStatusCode().value());
        assertThat(status).isEqualTo(401);
    }

    @Test
    void callbacksAreSignedNumberedAndCanBeSentTwice() throws Exception {
        String card = card();
        client().put()
                .uri("/sim/cards/{card}/callbacks", card)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("duplicate", true, "delayMillis", 0))
                .retrieve()
                .toBodilessEntity();
        String url = "http://localhost:" + port + "/test-callbacks";
        String id = authorize(key(), card, 1_000, url).getBody().get("id").asString();
        post("/v1/authorizations/" + id + "/captures", key(), Map.of());

        List<Receiver.Received> mine = awaitCallbacks(id, 4);

        assertThat(mine).allSatisfy(r -> {
            int comma = r.signature().indexOf(',');
            String timestamp = r.signature().substring("t=".length(), comma);
            assertThat(r.signature().substring(comma + 1))
                    .isEqualTo("v1=" + Signatures.hmac("test-secret", timestamp + "." + r.body()));
        });
        List<JsonNode> events = mine.stream().map(r -> json.readTree(r.body())).toList();
        assertThat(events.stream().map(e -> e.get("id").asString()).distinct()).hasSize(2);
        assertThat(events.stream().map(e -> e.get("sequence").asLong()).distinct())
                .containsExactlyInAnyOrder(1L, 2L);
    }

    private List<Receiver.Received> awaitCallbacks(String authorizationId, int count) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (true) {
            List<Receiver.Received> mine = receiver.received.stream()
                    .filter(r -> r.body().contains(authorizationId))
                    .toList();
            if (mine.size() >= count || System.nanoTime() > deadline) {
                assertThat(mine).hasSize(count);
                return mine;
            }
            Thread.sleep(50);
        }
    }

    private void fault(String card, String operation, String mode, long delayMillis) {
        client().post()
                .uri("/sim/cards/{card}/faults", card)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("operation", operation, "mode", mode, "delayMillis", delayMillis, "times", 1))
                .retrieve()
                .toBodilessEntity();
    }

    private JsonNode activity(String card) {
        return client().get().uri("/sim/cards/{card}", card).retrieve().body(JsonNode.class);
    }
}
