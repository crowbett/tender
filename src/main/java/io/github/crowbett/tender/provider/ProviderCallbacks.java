package io.github.crowbett.tender.provider;

import java.time.Clock;
import java.time.Instant;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * Receives the provider's callbacks: one is applied only if its signature checks out, and only once (see {@link
 * ProviderEventLog}). Any 2xx tells the provider to stop sending; anything else makes it try again.
 */
@RestController
class ProviderCallbacks {

    static final String PATH = "/api/v1/provider/callbacks";

    /** The parts of the provider's event tender reads; the rest of the body is ignored. */
    record Event(
            String id,
            String type,
            String authorizationId,
            String reference,
            @Nullable String declineCode,
            Instant expiresAt) {}

    private final CallbackSignature signature;
    private final ProviderEventLog received;
    private final JsonMapper json;
    private final Clock clock;

    ProviderCallbacks(ProviderProperties properties, ProviderEventLog received, JsonMapper json, Clock clock) {
        this.signature = new CallbackSignature(properties.callbackSecret(), properties.callbackTolerance());
        this.received = received;
        this.json = json;
        this.clock = clock;
    }

    @PostMapping(PATH)
    ResponseEntity<Void> receive(
            @RequestHeader(name = CallbackSignature.HEADER, required = false) @Nullable String header,
            @RequestBody byte[] body) {
        Instant now = clock.instant();
        signature.verify(header, body, now);
        Event event = json.readValue(body, Event.class);
        received.receive(
                new CardEvent(
                        event.id(),
                        event.type(),
                        event.authorizationId(),
                        event.reference(),
                        event.declineCode(),
                        event.expiresAt()),
                now);
        return ResponseEntity.ok().build();
    }
}
