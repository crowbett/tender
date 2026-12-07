package io.github.crowbett.tender.shared;

import java.net.URI;
import java.util.Locale;

/** Every business error tender returns, rendered as an RFC 9457 problem whose type is {@code /problems/<name>}. */
public enum ProblemType {
    UNAUTHENTICATED(401, "Unauthenticated"),
    ACCESS_DENIED(403, "Access denied"),
    NOT_FOUND(404, "Not found"),
    CURRENCY_MISMATCH(422, "Currency mismatch"),
    INVALID_WEBHOOK_URL(422, "Invalid webhook URL"),
    IDEMPOTENCY_KEY_REUSED(422, "Idempotency key reused"),
    PAYMENT_NOT_AUTHORIZED(409, "Payment not authorized"),
    PAYMENT_NOT_CAPTURED(409, "Payment not captured"),
    PAYMENT_BUSY(409, "Payment busy"),
    DISCREPANCY_CLOSED(409, "Discrepancy closed"),
    REQUEST_IN_PROGRESS(409, "Request in progress"),
    LEDGER_REFUSED(409, "Ledger refused the operation"),
    AMOUNT_EXCEEDS_AUTHORIZED(422, "Amount exceeds authorized"),
    REFUND_EXCEEDS_CAPTURED(422, "Refund exceeds captured"),
    SETTLE_UNAVAILABLE(503, "Ledger unavailable"),
    PROVIDER_UNAVAILABLE(503, "Card provider unavailable");

    private final int status;
    private final String title;

    ProblemType(int status, String title) {
        this.status = status;
        this.title = title;
    }

    public int status() {
        return status;
    }

    public String title() {
        return title;
    }

    public URI uri() {
        return URI.create("/problems/" + name().toLowerCase(Locale.ROOT).replace('_', '-'));
    }
}
