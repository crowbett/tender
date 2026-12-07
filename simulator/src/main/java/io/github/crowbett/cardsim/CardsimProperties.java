package io.github.crowbett.cardsim;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param apiKey the bearer key a merchant (tender) must send
 * @param callbackSecret the HMAC key callbacks are signed with
 * @param authorizationTtl how long an authorisation can be captured before it expires
 */
@ConfigurationProperties("cardsim")
record CardsimProperties(
        String apiKey,
        String callbackSecret,
        @DefaultValue("P7D") Duration authorizationTtl) {}
