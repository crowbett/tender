package io.github.crowbett.tender.webhook;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.http.client.HttpRedirects;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Delivers due webhook events: claims a batch, posts each to its merchant's endpoint at once on virtual threads, and
 * records the outcome. Redirects are not followed, and anything but a 2xx is a failure to be retried, so an endpoint
 * that is down, slow or broken still receives the event once it recovers. An endpoint whose host has come to resolve to
 * an address tender may not send to is not called; that too is a failed attempt, retried in case DNS changes back.
 */
@Component
class WebhookDispatcher {

    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);

    private final WebhookOutbox outbox;
    private final WebhookEndpoints endpoints;
    private final WebhookTargets targets;
    private final WebhookProperties properties;
    private final RestClient http;
    private final Clock clock;

    WebhookDispatcher(
            WebhookOutbox outbox,
            WebhookEndpoints endpoints,
            WebhookTargets targets,
            WebhookProperties properties,
            RestClient.Builder builder,
            Clock clock) {
        this.outbox = outbox;
        this.endpoints = endpoints;
        this.targets = targets;
        this.properties = properties;
        this.http = builder.clone()
                .requestFactory(ClientHttpRequestFactoryBuilder.jdk()
                        .build(HttpClientSettings.defaults()
                                .withTimeouts(properties.connectTimeout(), properties.readTimeout())
                                .withRedirects(HttpRedirects.DONT_FOLLOW)))
                .build();
        this.clock = clock;
    }

    /** Delivers one batch of due events; returns how many were delivered. */
    @Scheduled(
            fixedDelayString = "${tender.webhooks.interval:PT5S}",
            initialDelayString = "${tender.webhooks.interval:PT5S}")
    int dispatch() {
        Instant now = clock.instant();
        List<WebhookOutbox.Claimed> claimed = outbox.claim(now, now.plus(properties.lease()), properties.batchSize());
        AtomicInteger delivered = new AtomicInteger();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (WebhookOutbox.Claimed event : claimed) {
                executor.execute(() -> {
                    if (deliver(event)) {
                        delivered.incrementAndGet();
                    }
                });
            }
        }
        return delivered.get();
    }

    private boolean deliver(WebhookOutbox.Claimed event) {
        Optional<WebhookEndpoints.Endpoint> endpoint = endpoints.find(event.merchantId());
        Instant start = clock.instant();
        WebhookOutbox.Attempt attempt;
        if (endpoint.isEmpty()) {
            attempt = new WebhookOutbox.Attempt(start, Duration.ZERO, null, "the merchant has no webhook endpoint");
        } else {
            URI url = endpoint.get().url();
            Optional<String> refusal = targets.refusal(url);
            attempt = refusal.isPresent()
                    ? new WebhookOutbox.Attempt(start, Duration.ZERO, null, refusal.get())
                    : post(url, endpoint.get().secret(), event, start);
        }
        try {
            outbox.record(event, attempt);
        } catch (RuntimeException e) {
            // The claim's lease runs out and the event is sent again: at least once, never lost.
            log.warn("Could not record the delivery of webhook event {}", event.id(), e);
        }
        return attempt.delivered();
    }

    private WebhookOutbox.Attempt post(URI url, String secret, WebhookOutbox.Claimed event, Instant start) {
        try {
            int status = http.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(WebhookSignature.EVENT_ID, event.id().toString())
                    .header(
                            WebhookSignature.HEADER,
                            WebhookSignature.header(secret, start.getEpochSecond(), event.payload()))
                    .body(event.payload())
                    .exchange((request, response) -> response.getStatusCode().value());
            return new WebhookOutbox.Attempt(start, Duration.between(start, clock.instant()), status, null);
        } catch (RestClientException e) {
            String reason = e.getMostSpecificCause().getClass().getSimpleName() + ": "
                    + e.getMostSpecificCause().getMessage();
            log.info("Webhook event {} to merchant {} failed: {}", event.id(), event.merchantId(), reason);
            return new WebhookOutbox.Attempt(start, Duration.between(start, clock.instant()), null, reason);
        }
    }
}
