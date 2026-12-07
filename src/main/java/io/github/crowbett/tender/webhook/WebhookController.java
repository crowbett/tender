package io.github.crowbett.tender.webhook;

import io.github.crowbett.tender.security.Caller;
import io.github.crowbett.tender.shared.DomainException;
import io.github.crowbett.tender.shared.ProblemType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * A merchant's webhooks: where they go, and what happened to each. A FAILED event, or any other, is sent again on
 * request.
 */
@RestController
@Validated
@EnableConfigurationProperties(WebhookProperties.class)
class WebhookController {

    static final int MAX_LIST = 100;

    record EndpointRequest(@NotBlank @Size(max = 2048) String url) {}

    record EndpointView(URI url) {}

    /** The answer to registering an endpoint: the only time its signing secret is shown. */
    record RegisteredEndpoint(URI url, String secret) {}

    static final class EventNotFound extends DomainException {

        EventNotFound(UUID id) {
            super(ProblemType.NOT_FOUND, "webhook event " + id + " not found");
        }
    }

    static final class NoEndpoint extends DomainException {

        NoEndpoint() {
            super(ProblemType.NOT_FOUND, "no webhook endpoint is registered");
        }
    }

    private final WebhookEndpoints endpoints;
    private final WebhookOutbox outbox;
    private final Clock clock;

    WebhookController(WebhookEndpoints endpoints, WebhookOutbox outbox, Clock clock) {
        this.endpoints = endpoints;
        this.outbox = outbox;
        this.clock = clock;
    }

    /** Registers the endpoint, or moves it, with a new signing secret that is shown only now. */
    @PutMapping("/api/v1/webhook-endpoint")
    RegisteredEndpoint register(@AuthenticationPrincipal Caller caller, @Valid @RequestBody EndpointRequest request) {
        WebhookEndpoints.Endpoint endpoint = endpoints.register(caller.merchant(), request.url(), clock.instant());
        return new RegisteredEndpoint(endpoint.url(), endpoint.secret());
    }

    @GetMapping("/api/v1/webhook-endpoint")
    EndpointView endpoint(@AuthenticationPrincipal Caller caller) {
        return endpoints
                .find(caller.merchant())
                .map(endpoint -> new EndpointView(endpoint.url()))
                .orElseThrow(NoEndpoint::new);
    }

    @GetMapping("/api/v1/webhook-events")
    List<WebhookEventView> events(
            @AuthenticationPrincipal Caller caller,
            @RequestParam(required = false) WebhookOutbox.@Nullable Status status,
            @RequestParam(defaultValue = "20") @Positive @Max(MAX_LIST) int limit) {
        return outbox.recent(caller.merchant(), status, limit);
    }

    @GetMapping("/api/v1/webhook-events/{id}")
    WebhookEventView event(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        return outbox.find(caller.merchant(), id).orElseThrow(() -> new EventNotFound(id));
    }

    /** Queues the event to be sent again, with its original body and id, whatever happened to it before. */
    @PostMapping("/api/v1/webhook-events/{id}/replay")
    ResponseEntity<WebhookEventView> replay(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        if (!outbox.replay(caller.merchant(), id, clock.instant())) {
            throw new EventNotFound(id);
        }
        return ResponseEntity.accepted()
                .body(outbox.find(caller.merchant(), id).orElseThrow(() -> new EventNotFound(id)));
    }
}
