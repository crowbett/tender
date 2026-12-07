package io.github.crowbett.cardsim;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * The provider's book of authorisations and refunds, in memory. Every write takes an idempotency key: a repeat with the
 * same request returns the first answer, a refusal included, and a repeat with a different one is refused. Cards whose
 * token starts with {@code tok_decline} are declined; every other card is approved. Each capture and refund also waits
 * in {@link Settlements} for the next settlement file.
 */
@Component
class Processor {

    enum Status {
        AUTHORIZED,
        DECLINED,
        CAPTURED,
        VOIDED,
        EXPIRED
    }

    record Authorization(
            String id,
            String reference,
            String card,
            long amount,
            String currency,
            Status status,
            long capturedAmount,
            long refundedAmount,
            @Nullable String declineCode,
            Instant expiresAt,
            @Nullable String callbackUrl,
            long sequence,
            Instant createdAt) {

        Authorization moved(Status next, long captured, long refunded) {
            return new Authorization(
                    id,
                    reference,
                    card,
                    amount,
                    currency,
                    next,
                    captured,
                    refunded,
                    declineCode,
                    expiresAt,
                    callbackUrl,
                    sequence + 1,
                    createdAt);
        }
    }

    record Refund(String id, String authorizationId, String reference, long amount, Instant createdAt) {}

    /** An answer, and whether it replays an earlier request's. */
    record Answer<T>(T body, boolean replayed) {}

    private record Remembered(String fingerprint, Object body) {}

    private final Map<String, Authorization> authorizations = new HashMap<>();
    private final Map<String, Refund> refunds = new HashMap<>();
    private final Map<String, Remembered> idempotency = new HashMap<>();
    private final Map<String, CardsimException> refusals = new HashMap<>();
    private final Callbacks callbacks;
    private final Settlements settlements;
    private final CardsimProperties properties;
    private final Clock clock;

    Processor(Callbacks callbacks, Settlements settlements, CardsimProperties properties, Clock clock) {
        this.callbacks = callbacks;
        this.settlements = settlements;
        this.properties = properties;
        this.clock = clock;
    }

    synchronized Answer<Authorization> authorize(
            String key, String reference, String card, long amount, String currency, @Nullable String callbackUrl) {
        String fingerprint = String.join("|", "authorize", reference, card, Long.toString(amount), currency);
        Optional<Answer<Authorization>> replay = replay(key, fingerprint, Authorization.class);
        if (replay.isPresent()) {
            return replay.get();
        }
        Instant now = clock.instant();
        boolean declined = card.startsWith("tok_decline");
        Authorization created = new Authorization(
                UUID.randomUUID().toString(),
                reference,
                card,
                amount,
                currency,
                declined ? Status.DECLINED : Status.AUTHORIZED,
                0,
                0,
                declined ? "card_declined" : null,
                now.plus(properties.authorizationTtl()),
                callbackUrl,
                1,
                now);
        authorizations.put(created.id(), created);
        remember(key, fingerprint, created);
        callbacks.send(created, declined ? "authorization.declined" : "authorization.authorized", null);
        return new Answer<>(created, false);
    }

    synchronized Answer<Authorization> capture(String key, String id, @Nullable Long amount) {
        String fingerprint = String.join("|", "capture", id, String.valueOf(amount));
        Optional<Answer<Authorization>> replay = replay(key, fingerprint, Authorization.class);
        if (replay.isPresent()) {
            return replay.get();
        }
        Authorization authorization = authorized(id);
        long captured = amount == null ? authorization.amount() : amount;
        if (captured <= 0 || captured > authorization.amount()) {
            throw new CardsimException(
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    "amount-exceeds-authorized",
                    "Cannot capture " + captured + " of " + authorization.amount());
        }
        Authorization moved = save(authorization.moved(Status.CAPTURED, captured, 0));
        settlements.captured(moved, clock.instant());
        remember(key, fingerprint, moved);
        callbacks.send(moved, "authorization.captured", null);
        return new Answer<>(moved, false);
    }

    synchronized Answer<Authorization> voidAuthorization(String key, String id) {
        String fingerprint = String.join("|", "void", id);
        Optional<Answer<Authorization>> replay = replay(key, fingerprint, Authorization.class);
        if (replay.isPresent()) {
            return replay.get();
        }
        Authorization moved = save(authorized(id).moved(Status.VOIDED, 0, 0));
        remember(key, fingerprint, moved);
        callbacks.send(moved, "authorization.voided", null);
        return new Answer<>(moved, false);
    }

    synchronized Answer<Refund> refund(String key, String id, String reference, long amount) {
        String fingerprint = String.join("|", "refund", id, reference, Long.toString(amount));
        Optional<Answer<Refund>> replay = replay(key, fingerprint, Refund.class);
        if (replay.isPresent()) {
            return replay.get();
        }
        Authorization authorization = find(id);
        if (authorization.status() != Status.CAPTURED) {
            throw new CardsimException(HttpStatus.CONFLICT, "not-captured", "Authorization " + id + " is not captured");
        }
        long refunded = Math.addExact(authorization.refundedAmount(), amount);
        if (amount <= 0 || refunded > authorization.capturedAmount()) {
            throw new CardsimException(
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    "refund-exceeds-captured",
                    "Cannot refund " + amount + " more of " + authorization.capturedAmount());
        }
        Authorization moved = save(authorization.moved(Status.CAPTURED, authorization.capturedAmount(), refunded));
        Refund refund = new Refund(UUID.randomUUID().toString(), id, reference, amount, clock.instant());
        refunds.put(refund.id(), refund);
        settlements.refunded(moved, refund);
        remember(key, fingerprint, refund);
        callbacks.send(moved, "refund.succeeded", refund);
        return new Answer<>(refund, false);
    }

    /** Expires an authorisation now, as the card network does when it is never captured. */
    synchronized Authorization expire(String id) {
        Authorization authorization = find(id);
        if (authorization.status() != Status.AUTHORIZED) {
            throw new CardsimException(HttpStatus.CONFLICT, "not-authorized", "Authorization " + id + " is not open");
        }
        Authorization expired = save(authorization.moved(Status.EXPIRED, 0, 0));
        callbacks.send(expired, "authorization.expired", null);
        return expired;
    }

    synchronized Authorization find(String id) {
        Authorization authorization = authorizations.get(id);
        if (authorization == null) {
            throw new CardsimException(HttpStatus.NOT_FOUND, "not-found", "No authorization " + id);
        }
        return expireIfDue(authorization);
    }

    synchronized List<Authorization> findByReference(String reference) {
        List<Authorization> found = new ArrayList<>();
        for (Authorization authorization : List.copyOf(authorizations.values())) {
            if (authorization.reference().equals(reference)) {
                found.add(expireIfDue(authorization));
            }
        }
        return found;
    }

    synchronized List<Refund> refundsByReference(String reference) {
        return refunds.values().stream()
                .filter(r -> r.reference().equals(reference))
                .toList();
    }

    synchronized long authorizationsFor(String card) {
        return authorizations.values().stream()
                .filter(a -> a.card().equals(card))
                .count();
    }

    synchronized long refundsFor(String card) {
        return refunds.values().stream()
                .filter(r -> find(r.authorizationId()).card().equals(card))
                .count();
    }

    private Authorization authorized(String id) {
        Authorization authorization = find(id);
        if (authorization.status() == Status.EXPIRED) {
            throw new CardsimException(
                    HttpStatus.CONFLICT, "authorization-expired", "Authorization " + id + " expired");
        }
        if (authorization.status() != Status.AUTHORIZED) {
            throw new CardsimException(
                    HttpStatus.CONFLICT, "invalid-state", "Authorization " + id + " is " + authorization.status());
        }
        return authorization;
    }

    private Authorization expireIfDue(Authorization authorization) {
        if (authorization.status() != Status.AUTHORIZED || clock.instant().isBefore(authorization.expiresAt())) {
            return authorization;
        }
        Authorization expired = save(authorization.moved(Status.EXPIRED, 0, 0));
        callbacks.send(expired, "authorization.expired", null);
        return expired;
    }

    private Authorization save(Authorization authorization) {
        authorizations.put(authorization.id(), authorization);
        return authorization;
    }

    /**
     * Runs a keyed write, remembering a definite refusal (a 4xx) so a repeat with the key is refused the same way, as
     * real providers replay a stored error. A 5xx is not remembered: the write did not happen and may be tried again.
     */
    <T> T keyed(String key, Supplier<T> write) {
        CardsimException refused;
        synchronized (this) {
            refused = refusals.get(key);
        }
        if (refused != null) {
            throw refused;
        }
        try {
            return write.get();
        } catch (CardsimException e) {
            if (e.getStatusCode().is4xxClientError() && !e.is("idempotency-key-reused")) {
                synchronized (this) {
                    refusals.putIfAbsent(key, e);
                }
            }
            throw e;
        }
    }

    private <T> Optional<Answer<T>> replay(String key, String fingerprint, Class<T> type) {
        Remembered remembered = idempotency.get(key);
        if (remembered == null) {
            return Optional.empty();
        }
        if (!remembered.fingerprint().equals(fingerprint) || !type.isInstance(remembered.body())) {
            throw new CardsimException(
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    "idempotency-key-reused",
                    "Idempotency-Key " + key + " was used for a different request");
        }
        return Optional.of(new Answer<>(type.cast(remembered.body()), true));
    }

    private void remember(String key, String fingerprint, Object body) {
        idempotency.put(key, new Remembered(fingerprint, body));
    }
}
