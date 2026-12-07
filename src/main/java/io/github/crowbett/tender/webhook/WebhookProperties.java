package io.github.crowbett.tender.webhook;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How tender delivers webhooks. With the defaults an endpoint that stays down is tried 20 times over about two days,
 * waiting from 10 seconds up to 6 hours between tries, before the event is marked FAILED; the merchant can replay it.
 *
 * @param connectTimeout how long to wait to connect to an endpoint
 * @param readTimeout how long to wait for an endpoint's answer; a slow endpoint counts as a failure and is retried
 * @param initialBackoff the wait after the first failure, doubling after each one after it
 * @param maxBackoff the longest wait between tries
 * @param maxAttempts how many tries before the event is marked FAILED
 * @param lease how long a dispatcher owns a claimed event; one that dies mid-delivery leaves it due again after this,
 *     so it must outlast a delivery
 * @param batchSize how many due events one dispatch claims
 * @param requireHttps whether endpoints must use https; only local development and tests turn it off
 * @param allowPrivateNetworks whether endpoints may resolve to loopback, private or link-local addresses; only local
 *     development and tests turn it on (see {@link WebhookTargets})
 */
@ConfigurationProperties("tender.webhooks")
record WebhookProperties(
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("5s") Duration readTimeout,
        @DefaultValue("10s") Duration initialBackoff,
        @DefaultValue("6h") Duration maxBackoff,
        @DefaultValue("20") int maxAttempts,
        @DefaultValue("1m") Duration lease,
        @DefaultValue("20") int batchSize,
        @DefaultValue("true") boolean requireHttps,
        @DefaultValue("false") boolean allowPrivateNetworks) {

    WebhookProperties {
        if (lease.compareTo(connectTimeout.plus(readTimeout)) <= 0) {
            throw new IllegalStateException("tender.webhooks.lease (" + lease + ") must outlast a delivery ("
                    + connectTimeout.plus(readTimeout) + "), or two dispatchers could send one event at once");
        }
    }
}
