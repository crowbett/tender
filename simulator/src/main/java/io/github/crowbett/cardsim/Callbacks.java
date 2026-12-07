package io.github.crowbett.cardsim;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tells the merchant what happened to an authorisation, by posting a signed event to the callback URL it gave. Sent in
 * the background after the change, as a provider does; each event carries the authorisation's sequence number, which
 * only rises, so a receiver can put late or repeated events in order. A card can be told to have every event sent
 * twice, or late.
 */
@Component
class Callbacks implements DisposableBean {

    /** One change to an authorisation, or a refund of it, as the merchant receives it. */
    record Event(
            String id,
            String type,
            String authorizationId,
            String reference,
            Processor.Status status,
            long sequence,
            long amount,
            String currency,
            long capturedAmount,
            long refundedAmount,
            @Nullable String declineCode,
            Instant expiresAt,
            @Nullable String refundId,
            @Nullable String refundReference,
            @Nullable Long refundAmount,
            Instant occurredAt) {}

    private static final Logger log = LoggerFactory.getLogger(Callbacks.class);
    private static final int ATTEMPTS = 3;

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final RestClient http;
    private final JsonMapper json;
    private final Faults faults;
    private final CardsimProperties properties;
    private final Clock clock;

    Callbacks(RestClient.Builder http, JsonMapper json, Faults faults, CardsimProperties properties, Clock clock) {
        this.http = http.build();
        this.json = json;
        this.faults = faults;
        this.properties = properties;
        this.clock = clock;
    }

    void send(Processor.Authorization authorization, String type, Processor.@Nullable Refund refund) {
        String url = authorization.callbackUrl();
        if (url == null) {
            return;
        }
        Event event = new Event(
                UUID.randomUUID().toString(),
                type,
                authorization.id(),
                authorization.reference(),
                authorization.status(),
                authorization.sequence(),
                authorization.amount(),
                authorization.currency(),
                authorization.capturedAmount(),
                authorization.refundedAmount(),
                authorization.declineCode(),
                authorization.expiresAt(),
                refund == null ? null : refund.id(),
                refund == null ? null : refund.reference(),
                refund == null ? null : refund.amount(),
                clock.instant());
        String body = json.writeValueAsString(event);
        Faults.CallbackMode mode = faults.callbacks(authorization.card());
        executor.execute(() -> deliver(url, event, body, mode));
    }

    private void deliver(String url, Event event, String body, Faults.CallbackMode mode) {
        pause(mode.delay());
        for (int copy = 0; copy < (mode.duplicate() ? 2 : 1); copy++) {
            for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
                try {
                    String signature = Signatures.header(
                            properties.callbackSecret(), clock.instant().getEpochSecond(), body);
                    http.post()
                            .uri(url)
                            .contentType(MediaType.APPLICATION_JSON)
                            .header(Signatures.HEADER, signature)
                            .body(body)
                            .retrieve()
                            .toBodilessEntity();
                    break;
                } catch (RestClientException e) {
                    log.warn(
                            "Callback {} ({}) attempt {} failed: {}",
                            event.id(),
                            event.type(),
                            attempt,
                            e.getMessage());
                    pause(Duration.ofMillis(200L * attempt));
                }
            }
        }
    }

    private static void pause(Duration delay) {
        if (delay.isZero()) {
            return;
        }
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void destroy() {
        executor.shutdown();
    }
}
