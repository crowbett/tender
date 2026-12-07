package io.github.crowbett.tender.payment;

import io.github.crowbett.tender.provider.CardEvent;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies what the provider's callbacks say about a card authorisation, in the transaction that records the callback.
 * Only outcomes that move no money are applied: an authorisation made, declined or expired. A capture, void or refund
 * is recorded by the operation that asked for it, because its answer also decides what to post in settle.
 *
 * <p>An authorisation whose call got no answer is finished by the callback, under the payment's lock: if the
 * operation's runner records the same answer later, it finds the operation done and changes nothing. Every change is a
 * forward step in the payment's lifecycle, so a late or repeated callback can never undo a later one: events take effect
 * in state order however they arrive.
 */
@Component
class CardCallbacks {

    private static final Logger log = LoggerFactory.getLogger(CardCallbacks.class);

    private final PaymentStore store;
    private final Clock clock;

    CardCallbacks(PaymentStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    void on(CardEvent event) {
        Optional<Operation> authorize = authorizeOperation(event.reference());
        if (authorize.isEmpty()) {
            log.info("Provider event {} names no authorisation of tender's: {}", event.id(), event.reference());
            return;
        }
        Payment payment = store.lock(authorize.get().paymentId()).orElseThrow();
        Operation operation = store.operation(authorize.get().id());
        if (payment.method() != PaymentMethod.CARD
                || (payment.providerAuthorizationId() != null
                        && !payment.providerAuthorizationId().equals(event.authorizationId()))) {
            log.warn("Provider event {} does not match payment {}", event.id(), payment.id());
            return;
        }
        Instant now = clock.instant();
        switch (event.type()) {
            case CardEvent.AUTHORIZED -> authorized(payment, operation, event, now);
            case CardEvent.DECLINED -> {
                if (awaitingAnswer(payment, operation)) {
                    String reason = event.declineCode() == null ? "declined" : event.declineCode();
                    reason = reason.substring(0, Math.min(reason.length(), CardOperations.MAX_REASON));
                    store.failed(operation.id(), reason, now);
                    store.declined(payment.id(), reason, now);
                }
            }
            case CardEvent.EXPIRED -> {
                // An authorisation that expired before tender heard it was made was still made.
                Payment current = authorized(payment, operation, event, now);
                if (current.status() == PaymentStatus.AUTHORIZED && !store.hasOperationInFlight(payment.id())) {
                    store.moved(payment.id(), PaymentStatus.EXPIRED, now);
                }
            }
            default -> {
                // Captures, voids and refunds are recorded by the operations that made them.
            }
        }
    }

    /** Records the authorisation as made if tender is still waiting to hear; returns the payment as it now stands. */
    private Payment authorized(Payment payment, Operation operation, CardEvent event, Instant now) {
        if (!awaitingAnswer(payment, operation)) {
            return payment;
        }
        store.succeeded(operation.id(), null, event.authorizationId(), now);
        store.authorizedByCard(payment.id(), event.authorizationId(), event.expiresAt(), now);
        return store.lock(payment.id()).orElseThrow();
    }

    private static boolean awaitingAnswer(Payment payment, Operation operation) {
        return payment.status() == PaymentStatus.AUTHORIZING && operation.isPending();
    }

    /** The AUTHORIZE operation whose id tender gave the provider as the authorisation's reference. */
    private Optional<Operation> authorizeOperation(String reference) {
        UUID id;
        try {
            id = UUID.fromString(reference);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        return store.findOperation(id).filter(o -> o.kind() == Operation.Kind.AUTHORIZE);
    }
}
