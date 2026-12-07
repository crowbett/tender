package io.github.crowbett.tender.settle;

import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

/**
 * Tender's view of settle: wallets and merchant accounts it owns, holds that it posts or voids, and transfers. Every
 * money-moving call takes an idempotency key, so repeating a call whose outcome is unknown moves money at most once.
 *
 * <p>Throws {@link SettleRejectedException} for a definite refusal and {@link SettleUnavailableException} when the
 * outcome is unknown.
 */
@Component
public class SettleLedger {

    private final SettleApi api;
    private final SettleApi systemApi;
    private final SettleProperties properties;

    SettleLedger(
            @Qualifier("settleApi") SettleApi api,
            @Qualifier("settleSystemApi") SettleApi systemApi,
            SettleProperties properties) {
        this.api = api;
        this.systemApi = systemApi;
        this.properties = properties;
    }

    /** The longest one call can take before it gives up, counting a token fetch before it. */
    public Duration longestCall() {
        return properties.connectTimeout().plus(properties.readTimeout()).multipliedBy(2);
    }

    /** Opens a customer account (one that can never go negative) owned by tender. */
    public SettleAccount openAccount(String name, String currency) {
        return call(() -> api.openAccount(new SettleApi.OpenAccount(name, currency, "CUSTOMER")));
    }

    /**
     * Opens a SYSTEM account owned by tender, one that can go negative, such as a clearing account standing for money
     * the card network owes. Settle requires the accounts:system scope for it, so this call alone uses a token that
     * carries it.
     */
    public SettleAccount openSystemAccount(String name, String currency) {
        return call(() -> systemApi.openAccount(new SettleApi.OpenAccount(name, currency, "SYSTEM")));
    }

    public SettleAccount account(UUID id) {
        return call(() -> api.account(id));
    }

    /** Reserves {@code amount} from {@code source} for {@code destination} until it is posted, voided or expires. */
    public SettleTransfer hold(
            String key, UUID source, UUID destination, long amount, String currency, Duration timeout, String memo) {
        return call(() -> api.createTransfer(
                key,
                new SettleApi.CreateTransfer(source, destination, amount, currency, memo, true, timeout.toSeconds())));
    }

    /** Moves {@code amount} of a hold, at most what it reserved, and releases the rest. */
    public SettleTransfer post(String key, UUID pendingId, long amount) {
        return call(() -> api.post(key, pendingId, new SettleApi.PostPending(amount)));
    }

    /** Releases everything a hold reserved. */
    public SettleTransfer voidHold(String key, UUID pendingId) {
        return call(() -> api.voidPending(key, pendingId));
    }

    /** Moves {@code amount} now. */
    public SettleTransfer transfer(
            String key, UUID source, UUID destination, long amount, String currency, String memo) {
        return call(() -> api.createTransfer(
                key, new SettleApi.CreateTransfer(source, destination, amount, currency, memo, null, null)));
    }

    /**
     * Runs one call. No connection, no token and an unreadable answer all leave the outcome unknown, unlike a problem
     * response, which {@link SettleErrors} has already turned into a refusal.
     */
    private static <T> T call(Supplier<T> request) {
        try {
            return request.get();
        } catch (ResourceAccessException e) {
            throw new SettleUnavailableException("settle could not be reached: " + e.getMessage(), e);
        } catch (OAuth2AuthorizationException e) {
            throw new SettleUnavailableException(
                    "no token for settle: " + e.getError().getErrorCode(), e);
        } catch (RestClientException e) {
            throw new SettleUnavailableException("settle's answer could not be read: " + e.getMessage(), e);
        }
    }
}
