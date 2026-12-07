package io.github.crowbett.tender.settle;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Where settle is and how long to wait for it. The OAuth2 client registration {@code registrationId} (under {@code
 * spring.security.oauth2.client}) holds tender's credentials.
 */
@ConfigurationProperties("tender.settle")
record SettleProperties(
        URI baseUrl,
        @DefaultValue("settle") String registrationId,
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("5s") Duration readTimeout) {}
