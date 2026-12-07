package io.github.crowbett.cardsim;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param apiKey the bearer key a merchant (tender) must send
 * @param callbackSecret the HMAC key callbacks are signed with
 * @param authorizationTtl how long an authorisation can be captured before it expires
 * @param feeBasisPoints the provider's fee on a capture, in hundredths of a percent of its amount
 * @param feeFixed the provider's fixed fee on a capture, in minor units
 */
@ConfigurationProperties("cardsim")
record CardsimProperties(
        String apiKey,
        String callbackSecret,
        @DefaultValue("P7D") Duration authorizationTtl,
        @DefaultValue("290") long feeBasisPoints,
        @DefaultValue("30") long feeFixed) {}
