package io.github.crowbett.tender.payment;

import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.payment.OperationRunner.CallOutcome;
import io.github.crowbett.tender.payment.OperationRunner.Silent;
import io.github.crowbett.tender.provider.CardProvider;
import io.github.crowbett.tender.provider.ProviderAuthorization;
import io.github.crowbett.tender.provider.ProviderRefund;
import io.github.crowbett.tender.provider.ProviderRejectedException;
import io.github.crowbett.tender.provider.ProviderStatus;
import io.github.crowbett.tender.provider.ProviderUnavailableException;
import io.github.crowbett.tender.settle.SettleLedger;
import io.github.crowbett.tender.settle.SettleRejectedException;
import io.github.crowbett.tender.settle.SettleTransfer;
import io.github.crowbett.tender.settle.SettleUnavailableException;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The calls behind a card payment's operations. The provider moves the card's money; settle records it reaching the
 * merchant, from tender's clearing account for the currency. Every call uses the operation's key, so running an
 * operation again replays whatever already happened and finishes the rest.
 *
 * <p>When the provider gives no answer, even after retries, this asks it what happened, by tender's reference or the
 * authorisation, before deciding anything: a timed-out authorisation the provider made is recorded as made, never
 * declined and tried again with a new key, so a card is never charged twice. If the provider cannot say either, the
 * outcome stays unknown and the operation is run again later.
 */
@Component
class CardOperations {

    private static final Logger log = LoggerFactory.getLogger(CardOperations.class);

    /** An answer that cannot be right, such as settle refusing a credit from clearing: treated as no answer. */
    private static final class NoAnswer extends RuntimeException {
        private final Silent silent;

        NoAnswer(Silent silent, String message, Throwable cause) {
            super(message, cause);
            this.silent = silent;
        }
    }

    private final CardProvider provider;
    private final SettleLedger settle;
    private final Parties parties;

    CardOperations(CardProvider provider, SettleLedger settle, Parties parties) {
        this.provider = provider;
        this.settle = settle;
        this.parties = parties;
    }

    /** The longest failure or decline reason tender stores; a provider may send longer ones. */
    static final int MAX_REASON = 64;

    CallOutcome call(Operation operation, Payment payment) {
        try {
            return bounded(
                    switch (operation.kind()) {
                        case AUTHORIZE -> authorize(operation, payment);
                        case CAPTURE -> capture(operation, payment);
                        case VOID -> voidAuthorization(operation, payment);
                        case REFUND -> refund(operation, payment);
                    });
        } catch (ProviderUnavailableException e) {
            return unknown(operation, Silent.PROVIDER, e);
        } catch (SettleUnavailableException e) {
            return unknown(operation, Silent.LEDGER, e);
        } catch (NoAnswer e) {
            return unknown(operation, e.silent, e);
        }
    }

    private static CallOutcome unknown(Operation operation, Silent silent, RuntimeException e) {
        log.warn(
                "Operation {} on payment {} has no answer from the {} yet: {}",
                operation.id(),
                operation.paymentId(),
                silent.name().toLowerCase(Locale.ROOT),
                e.getMessage());
        return new CallOutcome.Unknown(silent);
    }

    private CallOutcome authorize(Operation operation, Payment payment) {
        String reference = operation.id().toString();
        ProviderAuthorization authorization;
        try {
            authorization = provider.authorize(
                    operation.settleKey(), reference, payment.card(), payment.amount(), payment.currency());
        } catch (ProviderRejectedException e) {
            return new CallOutcome.Rejected(e.problem(), PaymentStatus.DECLINED);
        } catch (ProviderUnavailableException e) {
            Optional<ProviderAuthorization> found = lookup(() -> provider.findAuthorization(reference));
            if (found.isEmpty()) {
                throw e;
            }
            authorization = found.get();
        }
        if (authorization.status() == ProviderStatus.DECLINED) {
            String reason = authorization.declineCode();
            return new CallOutcome.Rejected(reason == null ? "declined" : reason, PaymentStatus.DECLINED);
        }
        return new CallOutcome.Succeeded(null, authorization.id(), authorization.expiresAt());
    }

    /** Takes the money from the card, then credits the merchant from clearing, which can always be debited. */
    private CallOutcome capture(Operation operation, Payment payment) {
        String authorizationId = payment.authorization();
        try {
            provider.capture(operation.settleKey(), authorizationId, operation.amount());
        } catch (ProviderRejectedException e) {
            return refused(e);
        } catch (ProviderUnavailableException e) {
            ProviderAuthorization now = lookup(() -> provider.authorization(authorizationId));
            if (now.status() != ProviderStatus.CAPTURED || now.capturedAmount() != operation.amount()) {
                return settled(now).orElseThrow(() -> e);
            }
        }
        SettleTransfer credited = toMerchant(operation, payment, true, operation.settleKey());
        return new CallOutcome.Succeeded(credited.id(), authorizationId, null);
    }

    private CallOutcome voidAuthorization(Operation operation, Payment payment) {
        String authorizationId = payment.authorization();
        try {
            provider.voidAuthorization(operation.settleKey(), authorizationId);
        } catch (ProviderRejectedException e) {
            return refused(e);
        } catch (ProviderUnavailableException e) {
            ProviderAuthorization now = lookup(() -> provider.authorization(authorizationId));
            if (now.status() != ProviderStatus.VOIDED) {
                return settled(now).orElseThrow(() -> e);
            }
        }
        return new CallOutcome.Succeeded(null, authorizationId, null);
    }

    /**
     * Takes the money back from the merchant first, so a merchant that cannot cover the refund is refused before the
     * card is credited, then refunds the card. If the provider refuses, the merchant's money is put back. Running this
     * again after that relies on the provider repeating its refusal for the same key, as providers replay a stored
     * error, so a reversed refund never reaches the card.
     */
    private CallOutcome refund(Operation operation, Payment payment) {
        SettleTransfer debited;
        try {
            debited = toMerchant(operation, payment, false, operation.settleKey());
        } catch (SettleRejectedException e) {
            return new CallOutcome.Rejected(e.problem(), null);
        }
        String reference = operation.id().toString();
        ProviderRefund refund;
        try {
            refund = provider.refund(operation.settleKey(), payment.authorization(), reference, operation.amount());
        } catch (ProviderRejectedException e) {
            toMerchant(operation, payment, true, operation.settleKey() + "-reversal");
            return new CallOutcome.Rejected(e.problem(), null);
        } catch (ProviderUnavailableException e) {
            refund = lookup(() -> provider.findRefund(reference)).orElseThrow(() -> e);
        }
        return new CallOutcome.Succeeded(debited.id(), refund.id(), null);
    }

    /**
     * Asks the provider what happened after a call got no answer. A refusal of the question says nothing about the
     * call, so the outcome stays unknown.
     */
    private static <T> T lookup(Supplier<T> question) {
        try {
            return question.get();
        } catch (ProviderRejectedException e) {
            throw new NoAnswer(Silent.PROVIDER, "the provider refused to say what happened: " + e.problem(), e);
        }
    }

    /** A refusal whose reason fits where tender stores it. */
    static CallOutcome bounded(CallOutcome outcome) {
        if (outcome instanceof CallOutcome.Rejected(String failure, PaymentStatus holdBecame)
                && failure.length() > MAX_REASON) {
            return new CallOutcome.Rejected(failure.substring(0, MAX_REASON), holdBecame);
        }
        return outcome;
    }

    /** What a capture or void the provider refused means for the payment. */
    private static CallOutcome refused(ProviderRejectedException e) {
        return e.is("authorization-expired")
                ? new CallOutcome.Rejected("expired", PaymentStatus.EXPIRED)
                : new CallOutcome.Rejected(e.problem(), null);
    }

    /**
     * An authorisation that the operation found already settled some other way: expired, or captured or voided by
     * something else. Empty while it is still open, when only repeating the call can tell.
     */
    private static Optional<CallOutcome> settled(ProviderAuthorization authorization) {
        return switch (authorization.status()) {
            case AUTHORIZED -> Optional.empty();
            case EXPIRED -> Optional.of(new CallOutcome.Rejected("expired", PaymentStatus.EXPIRED));
            default ->
                Optional.of(new CallOutcome.Rejected(
                        "resolved-by-" + authorization.status().name().toLowerCase(Locale.ROOT), null));
        };
    }

    /**
     * Moves the operation's amount between clearing and the merchant: to the merchant for a capture or a reversed
     * refund, back to clearing for a refund. A refusal of a credit to the merchant would mean settle is misconfigured,
     * since clearing can go negative, so it is treated as no answer and the operation tried again; so is a refusal to
     * open the clearing account.
     */
    private SettleTransfer toMerchant(Operation operation, Payment payment, boolean credit, String key) {
        UUID clearing;
        try {
            clearing = parties.clearingAccount(payment.currency());
        } catch (SettleRejectedException e) {
            throw new NoAnswer(Silent.LEDGER, "settle refused to open the clearing account: " + e.problem(), e);
        }
        UUID merchant = parties.merchant(payment.merchantId()).settleAccountId();
        String memo = operation.kind().name().toLowerCase(Locale.ROOT) + " " + operation.id() + " of card payment "
                + payment.id();
        try {
            return credit
                    ? settle.transfer(key, clearing, merchant, operation.amount(), payment.currency(), memo)
                    : settle.transfer(key, merchant, clearing, operation.amount(), payment.currency(), memo);
        } catch (SettleRejectedException e) {
            if (!credit) {
                throw e;
            }
            log.error(
                    "Settle refused to credit merchant from clearing for operation {}: {}",
                    operation.id(),
                    e.problem());
            throw new NoAnswer(Silent.LEDGER, "settle refused a clearing credit: " + e.problem(), e);
        }
    }
}
