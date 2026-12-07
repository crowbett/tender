package io.github.crowbett.tender.provider;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * A change to an authorisation that the provider reported in a callback, published once its signature checked out and
 * it was not a repeat. {@code reference} is the one tender gave the authorisation.
 *
 * @param type such as {@code authorization.authorized}, {@code authorization.declined} or {@code
 *     authorization.expired}
 */
public record CardEvent(
        String id,
        String type,
        String authorizationId,
        String reference,
        @Nullable String declineCode,
        Instant expiresAt) {

    public static final String AUTHORIZED = "authorization.authorized";
    public static final String DECLINED = "authorization.declined";
    public static final String EXPIRED = "authorization.expired";
}
