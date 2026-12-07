package io.github.crowbett.tender.payment;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Finishes payments left between steps: an operation still PENDING a while after it was recorded means tender stopped,
 * or settle did not answer, after the intent was saved. Running it again repeats the settle call with the same key, so
 * settle either acts now or replays what it already did; either way the money moves once.
 *
 * <p>Also expires authorised payments whose hold, or card authorisation, is past its expiry with no call in flight, in
 * case settle's expiry event never arrived or arrived before tender knew the hold. Settle and the card provider refuse to
 * capture once an authorisation has expired, and nothing in flight means no capture can still succeed, so the payment
 * can only end EXPIRED.
 */
@Component
class PaymentRecovery {

    static final int BATCH_SIZE = 100;
    private static final Logger log = LoggerFactory.getLogger(PaymentRecovery.class);

    private final PaymentStore store;
    private final OperationRunner runner;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Duration grace;
    private final Duration expiryGrace;

    PaymentRecovery(
            PaymentStore store,
            OperationRunner runner,
            TransactionTemplate tx,
            Clock clock,
            @Value("${tender.recovery.grace:PT10S}") Duration grace,
            @Value("${tender.recovery.expiry-grace:PT1M}") Duration expiryGrace) {
        this.store = store;
        this.runner = runner;
        this.tx = tx;
        this.clock = clock;
        this.grace = grace;
        this.expiryGrace = expiryGrace;
    }

    /** Runs every operation that has waited longer than the grace period; returns how many got settle's answer. */
    @Scheduled(
            fixedDelayString = "${tender.recovery.interval:PT15S}",
            initialDelayString = "${tender.recovery.interval:PT15S}")
    int recover() {
        Instant now = clock.instant();
        List<Operation> stalled = store.stalled(now.minus(grace), now, BATCH_SIZE);
        int answered = 0;
        for (Operation operation : stalled) {
            try {
                if (runner.run(operation).answer() == OperationRunner.Answer.RECORDED) {
                    answered++;
                }
            } catch (RuntimeException e) {
                log.error("Could not recover operation {} on payment {}", operation.id(), operation.paymentId(), e);
            }
        }
        if (answered > 0) {
            log.info("Recovered {} of {} stalled payment operations", answered, stalled.size());
        }
        // Allow for the two services' clocks disagreeing a little about when a hold expires.
        expireOverdue(now.minus(expiryGrace));
        return answered;
    }

    /** Expires authorised payments whose hold expired before {@code cutoff}; returns how many. */
    int expireOverdue(Instant cutoff) {
        int expired = 0;
        for (UUID paymentId : store.overdue(cutoff, BATCH_SIZE)) {
            Boolean moved = tx.execute(status -> store.lock(paymentId)
                    .filter(p -> p.status() == PaymentStatus.AUTHORIZED)
                    .filter(p -> p.expiresAt() != null && p.expiresAt().isBefore(cutoff))
                    .filter(p -> !store.hasOperationInFlight(paymentId))
                    .map(p -> {
                        store.moved(paymentId, PaymentStatus.EXPIRED, clock.instant());
                        return true;
                    })
                    .orElse(false));
            if (Boolean.TRUE.equals(moved)) {
                expired++;
            }
        }
        if (expired > 0) {
            log.info("Expired {} payments whose holds outlived their timeout", expired);
        }
        return expired;
    }
}
