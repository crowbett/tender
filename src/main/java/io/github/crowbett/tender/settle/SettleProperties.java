package io.github.crowbett.tender.settle;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Where settle is and how long to wait for it. The OAuth2 client registrations (under {@code
 * spring.security.oauth2.client}) hold tender's credentials: {@code registrationId} for everyday calls, and {@code
 * systemRegistrationId}, which also asks for settle's accounts:system scope, only for opening SYSTEM accounts.
 */
@ConfigurationProperties("tender.settle")
record SettleProperties(
        URI baseUrl,
        @DefaultValue("settle") String registrationId,
        @DefaultValue("settle-system") String systemRegistrationId,
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("5s") Duration readTimeout) {}
