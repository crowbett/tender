package io.github.crowbett.tender;

import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Drives tender's API the way a merchant or operator would, and funds wallets the way a bank would: as a separate
 * settle client moving money from its own account, since tender has no power to create money.
 */
public final class TenderApi {

    public static final String OPERATOR_KEY = "tk_operator0test_operator-test-secret";

    private static final List<String> FRESH_CURRENCIES = Currency.getAvailableCurrencies().stream()
            .map(Currency::getCurrencyCode)
            .filter(code -> !code.equals("USD"))
            .sorted()
            .toList();
    private static final AtomicInteger CURRENCIES_USED = new AtomicInteger();

    public record Response(
            int status, JsonNode body, @Nullable String replayed) {

        public String text(String field) {
            return body.path(field).asString();
        }

        public long number(String field) {
            return body.path(field).asLong();
        }

        public UUID id() {
            return UUID.fromString(text("id"));
        }

        /** The last segment of a problem's type, such as {@code payment-busy}. */
        public String problem() {
            String type = text("type");
            return type.substring(type.lastIndexOf('/') + 1);
        }
    }

    public record Merchant(UUID id, UUID settleAccountId, String apiKey) {}

    public record Customer(UUID id, UUID settleAccountId) {}

    private final MockMvc mvc;
    private final JsonMapper json;
    private final RestClient settle;
    private final Map<String, UUID> bankAccounts = new ConcurrentHashMap<>();

    TenderApi(MockMvc mvc, JsonMapper json, String settleBaseUrl) {
        this.mvc = mvc;
        this.json = json;
        this.settle = RestClient.builder().baseUrl(settleBaseUrl).build();
    }

    public Merchant openMerchant(String currency) {
        Response response = post("/api/v1/merchants", OPERATOR_KEY, null, Map.of("name", "shop", "currency", currency));
        require(response, 201);
        return new Merchant(response.id(), UUID.fromString(response.text("settleAccountId")), response.text("apiKey"));
    }

    public Merchant openMerchant() {
        return openMerchant("USD");
    }

    /** A wallet customer holding {@code funds}, paid in by the bank. */
    public Customer openCustomer(long funds) {
        Response response = post("/api/v1/customers", OPERATOR_KEY, null, Map.of("name", "alice", "currency", "USD"));
        require(response, 201);
        Customer customer = new Customer(response.id(), UUID.fromString(response.text("settleAccountId")));
        if (funds > 0) {
            fund(customer.settleAccountId(), funds, "USD");
        }
        return customer;
    }

    public Response authorize(Merchant merchant, String key, Customer customer, long amount) {
        return post(
                "/api/v1/payments",
                merchant.apiKey(),
                key,
                Map.of("customerId", customer.id(), "amount", amount, "currency", "USD"));
    }

    public Response authorize(Merchant merchant, Customer customer, long amount) {
        return authorize(merchant, newKey(), customer, amount);
    }

    /** Asks to pay {@code amount} by {@code card}, a token from the card provider. */
    public Response authorizeCard(Merchant merchant, String key, String card, long amount) {
        return authorizeCard(merchant, key, card, amount, "USD");
    }

    public Response authorizeCard(Merchant merchant, String key, String card, long amount, String currency) {
        return post(
                "/api/v1/payments",
                merchant.apiKey(),
                key,
                Map.of("card", card, "amount", amount, "currency", currency));
    }

    /** A card payment of {@code amount} in {@code currency}, authorised and captured, failing the test if it was not. */
    public UUID capturedByCard(Merchant merchant, String card, long amount, String currency) {
        Response authorized = authorizeCard(merchant, newKey(), card, amount, currency);
        require(authorized, 201);
        Response captured = capture(merchant, authorized.id(), null);
        require(captured, 200);
        if (!"CAPTURED".equals(captured.text("status"))) {
            throw new AssertionError("expected CAPTURED: " + captured.body());
        }
        return authorized.id();
    }

    /**
     * An ISO 4217 currency no other test has used, so a test that reads the totals of a currency, such as its card
     * clearing account, sees only its own payments.
     */
    public static String freshCurrency() {
        int next = CURRENCIES_USED.getAndIncrement();
        if (next >= FRESH_CURRENCIES.size()) {
            throw new IllegalStateException("every ISO currency has been used");
        }
        return FRESH_CURRENCIES.get(next);
    }

    /** An operator's GET. */
    public Response operator(String path) {
        return send(MockMvcRequestBuilders.get(path), OPERATOR_KEY);
    }

    public Response authorizeCard(Merchant merchant, String card, long amount) {
        return authorizeCard(merchant, newKey(), card, amount);
    }

    /** An authorised card payment, failing the test if it was not. */
    public UUID authorizedByCard(Merchant merchant, String card, long amount) {
        Response response = authorizeCard(merchant, card, amount);
        require(response, 201);
        if (!"AUTHORIZED".equals(response.text("status"))) {
            throw new AssertionError("expected AUTHORIZED: " + response.body());
        }
        return response.id();
    }

    /** An authorised payment, failing the test if it was not. */
    public UUID authorized(Merchant merchant, Customer customer, long amount) {
        Response response = authorize(merchant, customer, amount);
        require(response, 201);
        if (!"AUTHORIZED".equals(response.text("status"))) {
            throw new AssertionError("expected AUTHORIZED: " + response.body());
        }
        return response.id();
    }

    public Response capture(Merchant merchant, String key, UUID payment, @Nullable Long amount) {
        return post(
                "/api/v1/payments/" + payment + "/capture",
                merchant.apiKey(),
                key,
                amount == null ? Map.of() : Map.of("amount", amount));
    }

    public Response capture(Merchant merchant, UUID payment, @Nullable Long amount) {
        return capture(merchant, newKey(), payment, amount);
    }

    public Response cancel(Merchant merchant, String key, UUID payment) {
        return post("/api/v1/payments/" + payment + "/cancel", merchant.apiKey(), key, null);
    }

    public Response cancel(Merchant merchant, UUID payment) {
        return cancel(merchant, newKey(), payment);
    }

    public Response refund(Merchant merchant, String key, UUID payment, long amount) {
        return post("/api/v1/payments/" + payment + "/refunds", merchant.apiKey(), key, Map.of("amount", amount));
    }

    public Response refund(Merchant merchant, UUID payment, long amount) {
        return refund(merchant, newKey(), payment, amount);
    }

    public Response payment(Merchant merchant, UUID payment) {
        return send(MockMvcRequestBuilders.get("/api/v1/payments/" + payment), merchant.apiKey());
    }

    public Response refunds(Merchant merchant, UUID payment) {
        return send(MockMvcRequestBuilders.get("/api/v1/payments/" + payment + "/refunds"), merchant.apiKey());
    }

    /** Registers the merchant's webhook endpoint; the answer holds the signing secret. */
    public Response registerWebhook(Merchant merchant, String url) {
        return send(
                MockMvcRequestBuilders.put("/api/v1/webhook-endpoint")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("url", url))),
                merchant.apiKey());
    }

    public Response get(Merchant merchant, String path) {
        return send(MockMvcRequestBuilders.get(path), merchant.apiKey());
    }

    /** Hands tender a provider callback: {@code body} exactly as signed, with no API key. */
    public Response callback(byte[] body, @Nullable String signature) {
        MockHttpServletRequestBuilder request = MockMvcRequestBuilders.post("/api/v1/provider/callbacks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (signature != null) {
            request.header("Cardsim-Signature", signature);
        }
        return send(request, null);
    }

    public Response post(String path, @Nullable String apiKey, @Nullable String key, @Nullable Object body) {
        MockHttpServletRequestBuilder request =
                MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (body != null) {
            request.content(json.writeValueAsString(body));
        }
        return send(request, apiKey);
    }

    public Response send(MockHttpServletRequestBuilder request, @Nullable String apiKey) {
        if (apiKey != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey);
        }
        try {
            MvcResult result = mvc.perform(request).andReturn();
            String content = result.getResponse().getContentAsString();
            return new Response(
                    result.getResponse().getStatus(),
                    json.readTree(content.isEmpty() ? "{}" : content),
                    result.getResponse().getHeader("Idempotent-Replayed"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String newKey() {
        return UUID.randomUUID().toString();
    }

    /** Moves {@code amount} from the bank's own settle account into {@code account}. */
    public void fund(UUID account, long amount, String currency) {
        String token = bankToken();
        UUID bank = bankAccounts.computeIfAbsent(
                currency,
                c -> settle.post()
                        .uri("/api/v1/accounts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("name", "bank-" + c, "currency", c, "kind", "SYSTEM"))
                        .retrieve()
                        .body(SettleId.class)
                        .id());
        settle.post()
                .uri("/api/v1/transfers")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of(
                        "sourceAccountId",
                        bank,
                        "destinationAccountId",
                        account,
                        "amount",
                        amount,
                        "currency",
                        currency))
                .retrieve()
                .toBodilessEntity();
    }

    private String bankToken() {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "client_credentials");
        form.add("scope", "accounts:read accounts:write transfers:write admin");
        return settle.post()
                .uri("/oauth2/token")
                .headers(h -> h.setBasicAuth(
                        TestcontainersConfiguration.BANK_CLIENT_ID, TestcontainersConfiguration.BANK_CLIENT_SECRET))
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(Token.class)
                .access_token();
    }

    private static void require(Response response, int status) {
        if (response.status() != status) {
            throw new AssertionError("expected " + status + " but got " + response.status() + ": " + response.body());
        }
    }

    private record SettleId(UUID id) {}

    @SuppressWarnings("MemberName")
    private record Token(String access_token) {}
}
