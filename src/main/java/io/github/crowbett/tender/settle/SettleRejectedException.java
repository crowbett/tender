package io.github.crowbett.tender.settle;

import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Settle answered with a client error (4xx) and an RFC 9457 problem: a definite answer, such as insufficient funds or a
 * hold already resolved, that repeating the call will not change.
 */
public final class SettleRejectedException extends RuntimeException {

    private final int status;
    private final String problem;
    private final Map<String, Object> properties;

    SettleRejectedException(int status, String problem, @Nullable String detail, Map<String, Object> properties) {
        super("settle rejected the call with " + status + " " + problem + (detail == null ? "" : ": " + detail));
        this.status = status;
        this.problem = problem;
        this.properties = Map.copyOf(properties);
    }

    public int status() {
        return status;
    }

    /** The problem type's last path segment, such as {@code insufficient-funds}. */
    public String problem() {
        return problem;
    }

    public boolean is(String problem) {
        return this.problem.equals(problem);
    }

    /** A string extension member of the problem, such as {@code resolutionType}, if settle sent one. */
    public @Nullable String property(String name) {
        Object value = properties.get(name);
        return value == null ? null : value.toString();
    }
}
