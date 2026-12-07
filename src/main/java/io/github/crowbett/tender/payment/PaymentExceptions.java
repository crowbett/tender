package io.github.crowbett.tender.payment;

import io.github.crowbett.tender.shared.DomainException;
import io.github.crowbett.tender.shared.ProblemType;
import java.util.Map;
import java.util.UUID;

/** The ways a payment request is refused, each an RFC 9457 problem. */
final class PaymentExceptions {

    private PaymentExceptions() {}

    /** Unknown, or another merchant's: the two look the same. */
    static final class NotFound extends DomainException {
        NotFound(UUID paymentId) {
            super(ProblemType.NOT_FOUND, "Payment " + paymentId + " not found");
        }
    }

    /** The payment is not in the state the operation needs; {@code paymentStatus} says where it is. */
    static final class WrongState extends DomainException {
        private final PaymentStatus status;

        WrongState(ProblemType type, UUID paymentId, PaymentStatus status) {
            super(type, "Payment " + paymentId + " is " + status);
            this.status = status;
        }

        @Override
        public Map<String, Object> properties() {
            return Map.of("paymentStatus", status.name());
        }
    }

    /** Another capture, cancel or refund of this payment is still waiting for settle; retry shortly. */
    static final class Busy extends DomainException {
        Busy(UUID paymentId) {
            super(ProblemType.PAYMENT_BUSY, "Payment " + paymentId + " has an operation in progress");
        }
    }

    /** The same request is still waiting for settle's answer; retry with the same key shortly. */
    static final class RequestInProgress extends DomainException {
        RequestInProgress(String key) {
            super(ProblemType.REQUEST_IN_PROGRESS, "The request with Idempotency-Key " + key + " is still in progress");
        }
    }

    /** Settle refused a capture or cancel tender allowed; {@code failure} is settle's reason. */
    static final class LedgerRefused extends DomainException {
        private final String failure;

        LedgerRefused(UUID paymentId, String failure) {
            super(
                    ProblemType.LEDGER_REFUSED,
                    "The ledger refused the operation on payment " + paymentId + ": " + failure);
            this.failure = failure;
        }

        @Override
        public Map<String, Object> properties() {
            return Map.of("failure", failure, "paymentStatus", PaymentStatus.AUTHORIZED.name());
        }
    }

    static final class AmountExceedsAuthorized extends DomainException {
        AmountExceedsAuthorized(UUID paymentId, long requested, long authorized) {
            super(
                    ProblemType.AMOUNT_EXCEEDS_AUTHORIZED,
                    "Capture of " + requested + " exceeds the " + authorized + " authorized for payment " + paymentId);
        }
    }

    static final class RefundExceedsCaptured extends DomainException {
        private final long refundable;

        RefundExceedsCaptured(UUID paymentId, long requested, long refundable) {
            super(
                    ProblemType.REFUND_EXCEEDS_CAPTURED,
                    "Refund of " + requested + " exceeds the " + refundable + " still refundable on payment "
                            + paymentId);
            this.refundable = refundable;
        }

        @Override
        public Map<String, Object> properties() {
            return Map.of("refundable", refundable);
        }
    }

    static final class KeyReused extends DomainException {
        KeyReused(String key) {
            super(ProblemType.IDEMPOTENCY_KEY_REUSED, "Idempotency key " + key + " was used for a different request");
        }
    }

    static final class CurrencyMismatch extends DomainException {
        CurrencyMismatch(String requested, String merchant, String customer) {
            super(
                    ProblemType.CURRENCY_MISMATCH,
                    "Payment in " + requested + " between a merchant in " + merchant + " and a wallet in " + customer);
        }

        CurrencyMismatch(String requested, String merchant) {
            super(ProblemType.CURRENCY_MISMATCH, "Payment in " + requested + " to a merchant in " + merchant);
        }
    }

    /**
     * The card provider did not give a definite answer, even after retries and asking what happened. The payment keeps
     * its operation in progress; the recovery job, or a retry with the same idempotency key, finishes it.
     */
    static final class ProviderUnavailable extends DomainException {
        private final UUID paymentId;

        ProviderUnavailable(UUID paymentId) {
            super(
                    ProblemType.PROVIDER_UNAVAILABLE,
                    "The card provider has not answered for payment " + paymentId
                            + "; retry with the same Idempotency-Key");
            this.paymentId = paymentId;
        }

        @Override
        public Map<String, Object> properties() {
            return Map.of("paymentId", paymentId);
        }
    }

    /**
     * Settle did not give a definite answer. The payment keeps its operation in progress; the recovery job, or a retry
     * with the same idempotency key, finishes it.
     */
    static final class LedgerUnavailable extends DomainException {
        private final UUID paymentId;

        LedgerUnavailable(UUID paymentId) {
            super(
                    ProblemType.SETTLE_UNAVAILABLE,
                    "The ledger has not answered for payment " + paymentId + "; retry with the same Idempotency-Key");
            this.paymentId = paymentId;
        }

        @Override
        public Map<String, Object> properties() {
            return Map.of("paymentId", paymentId);
        }
    }
}
