package io.github.crowbett.tender.provider;

/**
 * The provider gave no definite answer: it could not be reached, timed out, failed, or the circuit breaker is open. The
 * call may or may not have acted; asking the provider, or repeating the call with the same key, finds out.
 */
public final class ProviderUnavailableException extends RuntimeException {

    ProviderUnavailableException(String message) {
        super(message);
    }

    ProviderUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
