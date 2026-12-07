package io.github.crowbett.cardsim;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"cardsim.api-key=test-key", "cardsim.callback-secret=test-secret"})
class SettlementsTest {

    @LocalServerPort
    int port;

    @Autowired
    Settlements settlements;

    private RestClient client() {
        return RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultHeader("Authorization", "Bearer test-key")
                .defaultStatusHandler(HttpStatusCode::isError, (request, response) -> {})
                .build();
    }

    private JsonNode post(String path, Map<String, ?> body) {
        JsonNode answer = client().post()
                .uri(path)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        assertThat(answer).isNotNull();
        return answer;
    }

    /** Authorises and captures {@code amount} on a new card, returning the authorisation id. */
    private String captured(String card, long amount, String currency) {
        String id = post(
                        "/v1/authorizations",
                        Map.of(
                                "reference",
                                "ref-" + UUID.randomUUID(),
                                "card",
                                card,
                                "amount",
                                amount,
                                "currency",
                                currency))
                .get("id")
                .asString();
        post("/v1/authorizations/" + id + "/captures", Map.of());
        return id;
    }

    private JsonNode cut(String currency) {
        return client().post()
                .uri("/sim/settlements?currency={currency}", currency)
                .retrieve()
                .body(JsonNode.class);
    }

    /** The file's lines, each split into its columns, after the header. */
    private List<List<String>> lines(String fileId) {
        String csv = client().get()
                .uri("/v1/settlement-files/{id}", fileId)
                .retrieve()
                .body(String.class);
        assertThat(csv).startsWith("type,authorizationId,refundId,reference,amount,fee,currency,occurredAt\n");
        return csv.lines()
                .skip(1)
                .map(line -> Arrays.asList(line.split(",", -1)))
                .toList();
    }

    private void settlementFault(String card, String fault) {
        client().put()
                .uri("/sim/cards/{card}/settlement-fault", card)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("fault", fault))
                .retrieve()
                .toBodilessEntity();
    }

    private static String card() {
        return "tok_ok_" + UUID.randomUUID();
    }

    @Test
    void theFeeIsBasisPointsRoundedHalfUpPlusTheFixedPart() {
        assertThat(settlements.fee(500)).isEqualTo(15 + 30); // 14.5 rounds up
        assertThat(settlements.fee(499)).isEqualTo(14 + 30); // 14.471 rounds down
        assertThat(settlements.fee(1)).isEqualTo(30);
    }

    @Test
    void aFileSettlesEachCaptureAndRefundOnceWithControlTotals() {
        String id = captured(card(), 1_000, "EUR");
        JsonNode refund = post("/v1/authorizations/" + id + "/refunds", Map.of("reference", "r1", "amount", 300));
        captured(card(), 2_000, "GBP");

        JsonNode file = cut("EUR");

        assertThat(file.get("currency").asString()).isEqualTo("EUR");
        assertThat(file.get("lines").asInt()).isEqualTo(2);
        assertThat(file.get("captured").asLong()).isEqualTo(1_000);
        assertThat(file.get("refunded").asLong()).isEqualTo(300);
        assertThat(file.get("fees").asLong()).isEqualTo(29 + 30);
        assertThat(file.get("net").asLong()).isEqualTo(1_000 - 300 - 59);
        List<List<String>> lines = lines(file.get("id").asString());
        assertThat(lines).hasSize(2);
        assertThat(lines.getFirst().subList(0, 7))
                .containsExactly("CAPTURE", id, "", lines.getFirst().get(3), "1000", "59", "EUR");
        assertThat(lines.get(1).subList(0, 7))
                .containsExactly("REFUND", id, refund.get("id").asString(), "r1", "300", "0", "EUR");
        assertThat(cut("EUR").get("lines").asInt()).isZero();
        assertThat(cut("GBP").get("captured").asLong()).isEqualTo(2_000);
    }

    @Test
    void aCardsLinesCanBeLeftOutMisstatedOrRepeated() {
        String late = card();
        String misstated = card();
        String repeated = card();
        String lateId = captured(late, 1_000, "CHF");
        String misstatedId = captured(misstated, 1_000, "CHF");
        String repeatedId = captured(repeated, 1_000, "CHF");
        settlementFault(late, "OMIT");
        settlementFault(misstated, "MISSTATE");
        settlementFault(repeated, "DUPLICATE");

        JsonNode first = cut("CHF");
        JsonNode second = cut("CHF");

        List<List<String>> lines = lines(first.get("id").asString());
        assertThat(lines).extracting(l -> l.get(1)).containsExactlyInAnyOrder(misstatedId, repeatedId, repeatedId);
        assertThat(lines)
                .filteredOn(l -> l.get(1).equals(misstatedId))
                .singleElement()
                .satisfies(l -> {
                    assertThat(l.get(4)).isEqualTo("1001");
                    assertThat(l.get(5)).isEqualTo(String.valueOf(settlements.fee(1_001)));
                });
        assertThat(first.get("captured").asLong()).isEqualTo(3_001);
        assertThat(lines(second.get("id").asString())).extracting(l -> l.get(1)).containsExactly(lateId);
    }

    @Test
    void filesAreListedOldestFirstAndAfterOneAlreadySeen() {
        String first = cut("SEK").get("id").asString();
        String second = cut("SEK").get("id").asString();

        JsonNode all = client().get()
                .uri("/v1/settlement-files?currency=SEK")
                .retrieve()
                .body(JsonNode.class);
        JsonNode after = client().get()
                .uri("/v1/settlement-files?currency=SEK&after={id}", first)
                .retrieve()
                .body(JsonNode.class);

        assertThat(all.valueStream().map(f -> f.get("id").asString())).containsExactly(first, second);
        assertThat(after.valueStream().map(f -> f.get("id").asString())).containsExactly(second);
        int missing = client().get()
                .uri("/v1/settlement-files/{id}", "sf_nothing")
                .exchange((request, response) -> response.getStatusCode().value());
        assertThat(missing).isEqualTo(404);
    }
}
