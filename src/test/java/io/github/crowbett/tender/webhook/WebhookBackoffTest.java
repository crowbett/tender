package io.github.crowbett.tender.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

class WebhookBackoffTest {

    private static final Duration INITIAL = Duration.ofSeconds(10);
    private static final Duration CAP = Duration.ofHours(6);

    @RepeatedTest(20)
    void theWaitDoublesAfterEachFailureUpToTheCapLessAtMostAFifth() {
        assertBetween(WebhookOutbox.backoff(1, INITIAL, CAP), Duration.ofSeconds(8), Duration.ofSeconds(10));
        assertBetween(WebhookOutbox.backoff(2, INITIAL, CAP), Duration.ofSeconds(16), Duration.ofSeconds(20));
        assertBetween(WebhookOutbox.backoff(5, INITIAL, CAP), Duration.ofSeconds(128), Duration.ofSeconds(160));
        assertBetween(WebhookOutbox.backoff(12, INITIAL, CAP), Duration.ofSeconds(16_384), Duration.ofSeconds(20_480));
        assertBetween(WebhookOutbox.backoff(13, INITIAL, CAP), Duration.ofMinutes(288), CAP);
        assertBetween(WebhookOutbox.backoff(1_000, INITIAL, CAP), Duration.ofMinutes(288), CAP);
    }

    @Test
    void theDefaultsTryForAboutTwoDays() {
        Duration total = Duration.ZERO;
        for (int failures = 1; failures < 20; failures++) {
            total = total.plus(WebhookOutbox.backoff(failures, INITIAL, CAP));
        }
        assertThat(total).isBetween(Duration.ofHours(40), Duration.ofHours(54));
    }

    @Test
    void aLeaseThatDoesNotOutlastADeliveryIsRefusedAtStartup() {
        assertThatThrownBy(() -> new WebhookProperties(
                        Duration.ofSeconds(2),
                        Duration.ofSeconds(5),
                        INITIAL,
                        CAP,
                        20,
                        Duration.ofSeconds(7),
                        20,
                        true,
                        false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must outlast a delivery");
    }

    private static void assertBetween(Duration actual, Duration low, Duration high) {
        assertThat(actual).isBetween(low, high);
    }
}
