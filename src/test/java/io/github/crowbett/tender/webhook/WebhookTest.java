package io.github.crowbett.tender.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Customer;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.WebhookReceiver;
import io.github.crowbett.tender.payment.PaymentEvent;
import io.github.crowbett.webhookverifier.WebhookVerifier;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * Payment events reach the merchant's endpoint signed, at least once, whatever the endpoint does: it may fail, stall,
 * refuse connections or move. Every delivery is checked with the verifier sample a merchant would use. Retries here are
 * immediate and give up after three tries (see {@link IntegrationTest}); the waits are tested in {@link
 * WebhookBackoffTest}.
 */
@IntegrationTest
class WebhookTest {

    @Autowired
    TenderApi api;

    @Autowired
    WebhookReceiver receiver;

    @Autowired
    WebhookDispatcher dispatcher;

    @Autowired
    WebhookOutbox outbox;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    ApplicationEventPublisher events;

    @Autowired
    WebhookEndpoints endpoints;

    @Autowired
    WebhookProperties properties;

    @Autowired
    RestClient.Builder restClient;

    @Autowired
    Clock clock;

    @Test
    void everyPaymentChangeReachesTheEndpointSignedWithTheMerchantsSecret() {
        Merchant merchant = api.openMerchant();
        String endpoint = receiver.newEndpoint();
        WebhookVerifier verifier = verifier(api.registerWebhook(merchant, endpoint));
        Customer customer = api.openCustomer(5_000);
        UUID captured = api.authorized(merchant, customer, 1_000);
        api.capture(merchant, captured, 600L);
        api.refund(merchant, captured, 200);
        UUID cancelled = api.authorized(merchant, customer, 300);
        api.cancel(merchant, cancelled);

        dispatchUntilQuiet();

        List<WebhookReceiver.Delivery> deliveries = receiver.received(endpoint);
        assertThat(deliveries)
                .extracting(WebhookReceiver.Delivery::type)
                .containsExactlyInAnyOrder(
                        "payment.authorized",
                        "payment.captured",
                        "refund.succeeded",
                        "payment.authorized",
                        "payment.voided");
        for (WebhookReceiver.Delivery delivery : deliveries) {
            assertThatCode(() -> verifier.verify(delivery.signature(), delivery.body(), Instant.now()))
                    .doesNotThrowAnyException();
            assertThat(delivery.eventId()).isEqualTo(delivery.id());
        }
        JsonNode capture = only(deliveries, "payment.captured").event();
        assertThat(capture.path("payment").path("id").asString()).isEqualTo(captured.toString());
        assertThat(capture.path("payment").path("capturedAmount").asLong()).isEqualTo(600);
        JsonNode refund = only(deliveries, "refund.succeeded").event();
        assertThat(refund.path("refund").path("amount").asLong()).isEqualTo(200);
        assertThat(refund.has("payment")).isFalse();
    }

    @Test
    void aMerchantWithoutAnEndpointQueuesNothing() {
        Merchant merchant = api.openMerchant();
        api.authorized(merchant, api.openCustomer(1_000), 500);

        assertThat(eventCount(merchant)).isZero();
    }

    @Test
    void anEventIsQueuedOnlyIfItsChangeCommits() {
        Merchant merchant = api.openMerchant();
        api.registerWebhook(merchant, receiver.newEndpoint());

        tx.executeWithoutResult(status -> {
            events.publishEvent(event(merchant));
            status.setRollbackOnly();
        });
        assertThat(eventCount(merchant)).isZero();

        tx.executeWithoutResult(status -> events.publishEvent(event(merchant)));
        assertThat(eventCount(merchant)).isEqualTo(1);
    }

    @Test
    void anEndpointThatFailsIsRetriedUntilItAnswersAndEveryAttemptIsRecorded() {
        Merchant merchant = api.openMerchant();
        String endpoint = receiver.newEndpoint();
        api.registerWebhook(merchant, endpoint);
        receiver.fail(endpoint, 2, 500);
        api.authorized(merchant, api.openCustomer(1_000), 500);

        dispatchUntilQuiet();

        List<WebhookReceiver.Delivery> deliveries = receiver.received(endpoint);
        assertThat(deliveries).hasSize(3);
        assertThat(deliveries)
                .extracting(WebhookReceiver.Delivery::raw)
                .containsOnly(deliveries.getFirst().raw());
        Response event = api.get(
                merchant, "/api/v1/webhook-events/" + deliveries.getFirst().id());
        assertThat(event.text("status")).isEqualTo("DELIVERED");
        assertThat(statusCodes(event)).containsExactly(500, 500, 204);
    }

    @Test
    void aSlowEndpointTimesOutAndIsSentTheSameEventAgain() {
        Merchant merchant = api.openMerchant();
        String endpoint = receiver.newEndpoint();
        api.registerWebhook(merchant, endpoint);
        receiver.stall(endpoint, 1, 1_500);
        api.authorized(merchant, api.openCustomer(1_000), 500);

        dispatchUntilQuiet();

        List<WebhookReceiver.Delivery> deliveries = receiver.received(endpoint);
        assertThat(deliveries).hasSize(2);
        assertThat(deliveries.get(1).id()).isEqualTo(deliveries.get(0).id());
        Response event = api.get(
                merchant, "/api/v1/webhook-events/" + deliveries.getFirst().id());
        assertThat(event.text("status")).isEqualTo("DELIVERED");
        JsonNode timedOut = event.body().path("attempts").get(0);
        assertThat(timedOut.path("statusCode").isNull()).isTrue();
        assertThat(timedOut.path("error").asString()).containsIgnoringCase("timeout");
    }

    @Test
    void eventsForAnEndpointThatIsDownGoToTheEndpointItMovesToSignedWithTheNewSecret() {
        Merchant merchant = api.openMerchant();
        api.registerWebhook(merchant, WebhookReceiver.nowhere());
        api.authorized(merchant, api.openCustomer(1_000), 500);
        dispatcher.dispatch();
        String endpoint = receiver.newEndpoint();
        WebhookVerifier verifier = verifier(api.registerWebhook(merchant, endpoint));

        dispatchUntilQuiet();

        WebhookReceiver.Delivery delivery = only(receiver.received(endpoint), "payment.authorized");
        assertThatCode(() -> verifier.verify(delivery.signature(), delivery.body(), Instant.now()))
                .doesNotThrowAnyException();
        Response event = api.get(merchant, "/api/v1/webhook-events/" + delivery.id());
        JsonNode refused = event.body().path("attempts").get(0);
        assertThat(refused.path("statusCode").isNull()).isTrue();
        assertThat(refused.path("error").asString()).isNotBlank();
        assertThat(statusCodes(event)).containsExactly(204);
    }

    @Test
    void anEventThatFailsEveryTryIsMarkedFailedAndAReplaySendsTheSameBody() {
        Merchant merchant = api.openMerchant();
        String endpoint = receiver.newEndpoint();
        api.registerWebhook(merchant, endpoint);
        receiver.fail(endpoint, 3, 503);
        api.authorized(merchant, api.openCustomer(1_000), 500);
        dispatchUntilQuiet();
        String id = receiver.received(endpoint).getFirst().id();
        assertThat(api.get(merchant, "/api/v1/webhook-events/" + id).text("status"))
                .isEqualTo("FAILED");
        Response failed = api.get(merchant, "/api/v1/webhook-events?status=FAILED");
        assertThat(failed.body().findValuesAsString("id")).contains(id);

        Response replay = api.post("/api/v1/webhook-events/" + id + "/replay", merchant.apiKey(), null, null);
        assertThat(replay.status()).isEqualTo(202);
        assertThat(replay.text("status")).isEqualTo("PENDING");
        dispatchUntilQuiet();

        List<WebhookReceiver.Delivery> deliveries = receiver.received(endpoint);
        assertThat(deliveries).hasSize(4);
        assertThat(deliveries.getLast().raw()).isEqualTo(deliveries.getFirst().raw());
        Response event = api.get(merchant, "/api/v1/webhook-events/" + id);
        assertThat(event.text("status")).isEqualTo("DELIVERED");
        assertThat(statusCodes(event)).containsExactly(503, 503, 503, 204);
    }

    @Test
    void aMerchantCannotSeeOrReplayAnotherMerchantsEvents() {
        Merchant owner = api.openMerchant();
        String endpoint = receiver.newEndpoint();
        api.registerWebhook(owner, endpoint);
        api.authorized(owner, api.openCustomer(1_000), 500);
        dispatchUntilQuiet();
        String id = receiver.received(endpoint).getFirst().id();
        Merchant other = api.openMerchant();

        assertThat(api.get(other, "/api/v1/webhook-events/" + id).status()).isEqualTo(404);
        assertThat(api.post("/api/v1/webhook-events/" + id + "/replay", other.apiKey(), null, null)
                        .status())
                .isEqualTo(404);
        assertThat(api.get(other, "/api/v1/webhook-events").body().findValuesAsString("id"))
                .doesNotContain(id);
    }

    @Test
    void dispatchersRunningAtOnceSendEachEventOnce() throws Exception {
        Merchant merchant = api.openMerchant();
        String endpoint = receiver.newEndpoint();
        api.registerWebhook(merchant, endpoint);
        receiver.stall(endpoint, 10, 200);
        Customer customer = api.openCustomer(10_000);
        for (int i = 0; i < 10; i++) {
            api.authorized(merchant, customer, 100);
        }

        List<Callable<Integer>> dispatches = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            dispatches.add(dispatcher::dispatch);
        }
        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            for (Future<Integer> done : executor.invokeAll(dispatches)) {
                done.get();
            }
        }

        List<WebhookReceiver.Delivery> deliveries = receiver.received(endpoint);
        assertThat(deliveries).hasSize(10);
        assertThat(Set.copyOf(
                        deliveries.stream().map(WebhookReceiver.Delivery::id).toList()))
                .hasSize(10);
    }

    @Test
    void claimsMadeAtTheSameMomentNeverShareAnEvent() throws Exception {
        Merchant merchant = api.openMerchant();
        api.registerWebhook(merchant, receiver.newEndpoint());
        tx.executeWithoutResult(status -> {
            for (int i = 0; i < 40; i++) {
                events.publishEvent(event(merchant));
            }
        });
        Instant now = Instant.now().plusSeconds(1);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<List<WebhookOutbox.Claimed>>> claims = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            claims.add(() -> {
                start.await();
                return outbox.claim(now, now.plusSeconds(60), 40);
            });
        }

        List<UUID> claimed = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            List<Future<List<WebhookOutbox.Claimed>>> done = new ArrayList<>();
            for (Callable<List<WebhookOutbox.Claimed>> claim : claims) {
                done.add(executor.submit(claim));
            }
            start.countDown();
            for (Future<List<WebhookOutbox.Claimed>> each : done) {
                each.get().forEach(event -> claimed.add(event.id()));
            }
        } finally {
            // Leave nothing for other tests' dispatches: these events were only ever claimed.
            jdbc.sql("""
                            update webhook_event set status = 'DELIVERED', delivered_at = now(), claimed_by = null
                            where merchant_id = ?
                            """).param(merchant.id()).update();
        }

        assertThat(claimed).doesNotHaveDuplicates();
    }

    @Test
    void anEndpointMustBeAnHttpUrlWithoutCredentials() {
        Merchant merchant = api.openMerchant();

        assertThat(api.registerWebhook(merchant, "ftp://example.com/hooks").problem())
                .isEqualTo("invalid-webhook-url");
        assertThat(api.registerWebhook(merchant, "https://user:pass@example.com/hooks")
                        .problem())
                .isEqualTo("invalid-webhook-url");
        assertThat(api.get(merchant, "/api/v1/webhook-endpoint").status()).isEqualTo(404);
        Response registered = api.registerWebhook(merchant, "https://example.com/hooks");
        assertThat(registered.text("secret")).startsWith("whsec_");
        assertThat(api.get(merchant, "/api/v1/webhook-endpoint").body().has("secret"))
                .isFalse();
    }

    /**
     * Tests allow private networks, since the receiver runs on this machine; here they are refused. An endpoint on a
     * private address is refused at registration, and one whose host has come to resolve to one is never called: the
     * attempt fails and is retried, and the same event reaches the endpoint once sending there is allowed again.
     */
    @Test
    void anEndpointOnAPrivateNetworkIsRefusedAndNeverCalled() {
        WebhookProperties strict = new WebhookProperties(
                properties.connectTimeout(),
                properties.readTimeout(),
                properties.initialBackoff(),
                properties.maxBackoff(),
                properties.maxAttempts(),
                properties.lease(),
                properties.batchSize(),
                properties.requireHttps(),
                false);
        WebhookTargets publicOnly = new WebhookTargets(strict);
        Merchant merchant = api.openMerchant();

        assertThatThrownBy(() -> new WebhookEndpoints(jdbc, strict, publicOnly)
                        .register(merchant.id(), "http://169.254.169.254/latest/meta-data", Instant.now()))
                .isInstanceOf(WebhookEndpoints.InvalidUrl.class)
                .hasMessageContaining("not a public address");

        String endpoint = receiver.newEndpoint();
        api.registerWebhook(merchant, endpoint);
        api.authorized(merchant, api.openCustomer(1_000), 500);
        new WebhookDispatcher(outbox, endpoints, publicOnly, strict, restClient, clock).dispatch();

        assertThat(receiver.received(endpoint)).isEmpty();
        UUID id = jdbc.sql("select id from webhook_event where merchant_id = ?")
                .param(merchant.id())
                .query(UUID.class)
                .single();
        Response event = api.get(merchant, "/api/v1/webhook-events/" + id);
        assertThat(event.text("status")).isEqualTo("PENDING");
        assertThat(event.body().path("attempts").get(0).path("error").asString())
                .isEqualTo("the webhook URL's host is not a public address");

        dispatchUntilQuiet();

        assertThat(receiver.received(endpoint))
                .extracting(WebhookReceiver.Delivery::id)
                .containsExactly(id.toString());
    }

    /** Runs the dispatcher until no event is due, as the schedule would, with retries due at once in these tests. */
    private void dispatchUntilQuiet() {
        for (int round = 0; round < 20; round++) {
            // The dispatcher's clock, not the database's: the two can differ by a few milliseconds.
            int due = jdbc.sql("select count(*) from webhook_event where status = 'PENDING' and next_attempt_at <= ?")
                    .param(Instant.now().atOffset(ZoneOffset.UTC))
                    .query(Integer.class)
                    .single();
            if (due == 0) {
                return;
            }
            dispatcher.dispatch();
        }
        throw new AssertionError("webhook events were still due after 20 dispatches");
    }

    private long eventCount(Merchant merchant) {
        return jdbc.sql("select count(*) from webhook_event where merchant_id = ?")
                .param(merchant.id())
                .query(Long.class)
                .single();
    }

    private static PaymentEvent event(Merchant merchant) {
        return new PaymentEvent(UUID.randomUUID(), "payment.voided", merchant.id(), null, null, Instant.now());
    }

    private static WebhookVerifier verifier(Response registered) {
        assertThat(registered.status()).isEqualTo(200);
        return new WebhookVerifier(registered.text("secret"), Duration.ofMinutes(5));
    }

    private static WebhookReceiver.Delivery only(List<WebhookReceiver.Delivery> deliveries, String type) {
        List<WebhookReceiver.Delivery> matching =
                deliveries.stream().filter(d -> d.type().equals(type)).toList();
        assertThat(matching).hasSize(1);
        return matching.getFirst();
    }

    private static List<Integer> statusCodes(Response event) {
        List<Integer> codes = new ArrayList<>();
        for (JsonNode attempt : event.body().path("attempts")) {
            if (!attempt.path("statusCode").isNull()) {
                codes.add(attempt.path("statusCode").asInt());
            }
        }
        return codes;
    }
}
