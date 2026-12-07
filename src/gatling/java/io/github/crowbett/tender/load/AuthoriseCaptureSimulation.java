package io.github.crowbett.tender.load;

import static io.gatling.javaapi.core.CoreDsl.StringBody;
import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.global;
import static io.gatling.javaapi.core.CoreDsl.jsonPath;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.core.Simulation;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Closed-model load on a wallet payment's two calls across both services: a fixed number of concurrent merchants'
 * clients, each authorising a payment as soon as its last one is captured, then capturing it. Authorising takes
 * tender's full path (API key, idempotency key, saga record, then settle's pending transfer from the customer's wallet,
 * with settle's own token, locks, journal and outbox); capturing posts that hold in settle the same way.
 *
 * <p>Configured by environment: {@code TENDER_URL} (http://localhost:8081), {@code SETTLE_URL}
 * (http://localhost:8080), {@code USERS} (32), {@code DURATION_SECONDS} (60), {@code MERCHANTS} (10) and
 * {@code CUSTOMERS} (1000).
 */
public final class AuthoriseCaptureSimulation extends Simulation {

    private static final String TENDER_URL = setting("TENDER_URL", "http://localhost:8081");
    private static final String SETTLE_URL = setting("SETTLE_URL", "http://localhost:8080");
    private static final int USERS = Integer.parseInt(setting("USERS", "32"));
    private static final int DURATION_SECONDS = Integer.parseInt(setting("DURATION_SECONDS", "60"));
    private static final int MERCHANTS = Integer.parseInt(setting("MERCHANTS", "10"));
    private static final int CUSTOMERS = Integer.parseInt(setting("CUSTOMERS", "1000"));

    public AuthoriseCaptureSimulation() {
        PaymentFixture fixture = PaymentFixture.prepare(TENDER_URL, SETTLE_URL, MERCHANTS, CUSTOMERS);
        List<String> merchants = fixture.merchantKeys();
        List<String> customers = fixture.customers();

        ScenarioBuilder payments = scenario("authorise and capture")
                .exec(session -> {
                    ThreadLocalRandom random = ThreadLocalRandom.current();
                    return session.set("merchant", merchants.get(random.nextInt(merchants.size())))
                            .set("customer", customers.get(random.nextInt(customers.size())))
                            .set("amount", 1 + random.nextInt(100));
                })
                .exec(http("authorise")
                        .post("/api/v1/payments")
                        .header("Authorization", "Bearer #{merchant}")
                        .header("Idempotency-Key", session -> UUID.randomUUID().toString())
                        .body(StringBody("""
                                {"customerId": "#{customer}", "amount": #{amount}, "currency": "USD"}"""))
                        .asJson()
                        .check(
                                status().is(201),
                                jsonPath("$.status").is("AUTHORIZED"),
                                jsonPath("$.id").saveAs("id")))
                .exec(http("capture")
                        .post("/api/v1/payments/#{id}/capture")
                        .header("Authorization", "Bearer #{merchant}")
                        .header("Idempotency-Key", session -> UUID.randomUUID().toString())
                        .asJson()
                        .check(status().is(200), jsonPath("$.status").is("CAPTURED")));

        setUp(payments.injectClosed(constantConcurrentUsers(USERS).during(DURATION_SECONDS)))
                .protocols(http.baseUrl(TENDER_URL).shareConnections())
                .assertions(global().failedRequests().count().is(0L));
    }

    private static String setting(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
