package io.github.crowbett.tender.load;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Prepares a load test through the public APIs, outside the measurement: merchants and customers opened in tender with
 * the demo operator key, and each customer's wallet funded in settle by a bank account, with settle's demo admin
 * client, far beyond what the run can spend, so no payment is declined for lack of funds.
 */
record PaymentFixture(List<String> merchantKeys, List<String> customers) {

    private static final String OPERATOR_KEY = "tk_demooperator_demo-operator-secret";
    private static final long FUNDING = 1_000_000_000L;
    private static final JsonMapper JSON = new JsonMapper();

    static PaymentFixture prepare(String tenderUrl, String settleUrl, int merchantCount, int customerCount) {
        try (HttpClient http = HttpClient.newHttpClient()) {
            Api tender = new Api(http, tenderUrl, OPERATOR_KEY);
            Api settle = new Api(http, settleUrl, settleToken(http, settleUrl));
            String bank = settle.post("/api/v1/accounts", """
                            {"name": "bank", "currency": "USD", "kind": "SYSTEM"}""").get("id").asString();
            List<String> merchants = new ArrayList<>();
            for (int i = 0; i < merchantCount; i++) {
                merchants.add(tender.post("/api/v1/merchants", party("merchant " + i))
                        .get("apiKey")
                        .asString());
            }
            List<String> customers = new ArrayList<>();
            for (int i = 0; i < customerCount; i++) {
                JsonNode customer = tender.post("/api/v1/customers", party("customer " + i));
                settle.post("/api/v1/transfers", """
                        {"sourceAccountId": "%s", "destinationAccountId": "%s", "amount": %d, "currency": "USD"}""".formatted(
                                bank, customer.get("settleAccountId").asString(), FUNDING));
                customers.add(customer.get("id").asString());
            }
            return new PaymentFixture(List.copyOf(merchants), List.copyOf(customers));
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Could not prepare tender at " + tenderUrl + " and settle at " + settleUrl, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String party(String name) {
        return """
                {"name": "%s", "currency": "USD"}""".formatted(name);
    }

    private static String settleToken(HttpClient http, String settleUrl) throws IOException, InterruptedException {
        String basic =
                Base64.getEncoder().encodeToString("demo-admin:demo-admin-secret".getBytes(StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(URI.create(settleUrl + "/oauth2/token"))
                .header("Authorization", "Basic " + basic)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "grant_type=client_credentials&scope=accounts:write%20transfers:write%20admin"))
                .build();
        return send(http, request).get("access_token").asString();
    }

    private static JsonNode send(HttpClient http, HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException(
                    request.uri() + " returned " + response.statusCode() + ": " + response.body());
        }
        return JSON.readTree(response.body());
    }

    private record Api(HttpClient http, String baseUrl, String bearer) {

        JsonNode post(String path, String body) throws IOException, InterruptedException {
            return send(
                    http,
                    HttpRequest.newBuilder(URI.create(baseUrl + path))
                            .header("Authorization", "Bearer " + bearer)
                            .header("Content-Type", "application/json")
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build());
        }
    }
}
