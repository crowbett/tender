package io.github.crowbett.tender.settle;

/**
 * Settle could not be reached, timed out or failed (5xx). The outcome is unknown: the call may or may not have taken
 * effect, so the caller repeats it later with the same idempotency key instead of assuming either.
 */
public final class SettleUnavailableException extends RuntimeException {

    SettleUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    SettleUnavailableException(String message) {
        super(message);
    }
}
