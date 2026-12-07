package io.github.crowbett.tender.security;

import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The holder of an API key: a merchant, which reaches only its own payments, or an operator ({@code merchantId} null),
 * which manages merchants and customers.
 */
public record Caller(UUID keyId, @Nullable UUID merchantId) {

    public static final String MERCHANT = "MERCHANT";
    public static final String OPERATOR = "OPERATOR";

    public boolean isOperator() {
        return merchantId == null;
    }

    /** The merchant this key acts for; only merchant routes call it, and they admit only merchant keys. */
    public UUID merchant() {
        if (merchantId == null) {
            throw new IllegalStateException("an operator key acts for no merchant");
        }
        return merchantId;
    }

    String role() {
        return isOperator() ? OPERATOR : MERCHANT;
    }
}
