package io.github.crowbett.tender.shared;

import java.util.Map;

/** A business-rule violation that maps to a {@link ProblemType}, with optional extension members for the problem. */
public abstract class DomainException extends RuntimeException {

    private final ProblemType type;

    protected DomainException(ProblemType type, String detail) {
        super(detail);
        this.type = type;
    }

    public ProblemType type() {
        return type;
    }

    /** Extra members of the problem body, for clients that act on them. */
    public Map<String, Object> properties() {
        return Map.of();
    }
}
