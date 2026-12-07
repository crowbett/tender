package io.github.crowbett.tender.provider;

import org.jspecify.annotations.Nullable;

/**
 * The provider refused the call with a 400, 404, 409 or 422 problem, such as an expired authorisation or a refund
 * larger than the capture: a definite answer that repeating the call will not change.
 */
public final class ProviderRejectedException extends RuntimeException {

    private final String problem;

    ProviderRejectedException(int status, String problem, @Nullable String detail) {
        super("the provider rejected the call with " + status + " " + problem + (detail == null ? "" : ": " + detail));
        this.problem = problem;
    }

    /** The problem type's last path segment, such as {@code authorization-expired}. */
    public String problem() {
        return problem;
    }

    public boolean is(String problem) {
        return this.problem.equals(problem);
    }
}
