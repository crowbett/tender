package io.github.crowbett.webhookverifier;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.crowbett.webhookverifier.WebhookVerifier.InvalidSignatureException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/** The verifier accepts what tender signs and refuses a tampered body, another secret or a stale timestamp. */
class WebhookVerifierTest {

    private static final String SECRET = "whsec_test";
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");
    private static final String BODY = "{\"id\":\"3f1c\",\"type\":\"payment.captured\"}";

    private final WebhookVerifier verifier = new WebhookVerifier(SECRET, Duration.ofMinutes(5));

    /** Signs as tender does. */
    private static String sign(String secret, long timestamp, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "t=" + timestamp + ",v1="
                + HexFormat.of().formatHex(mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void acceptsAWebhookTenderSignedJustNow() throws Exception {
        String header = sign(SECRET, NOW.getEpochSecond() - 30, BODY);

        assertThatCode(() -> verifier.verify(header, bytes(BODY), NOW)).doesNotThrowAnyException();
    }

    @Test
    void refusesATamperedBody() throws Exception {
        String header = sign(SECRET, NOW.getEpochSecond(), BODY);
        String tampered = BODY.replace("captured", "refunded");

        assertThatThrownBy(() -> verifier.verify(header, bytes(tampered), NOW))
                .isInstanceOf(InvalidSignatureException.class)
                .hasMessage("signature does not match");
    }

    @Test
    void refusesAStaleTimestampEvenWithAGenuineSignature() throws Exception {
        String header = sign(SECRET, NOW.getEpochSecond() - 301, BODY);

        assertThatThrownBy(() -> verifier.verify(header, bytes(BODY), NOW))
                .isInstanceOf(InvalidSignatureException.class)
                .hasMessage("timestamp outside the tolerance");
    }

    @Test
    void refusesAMovedTimestampAndAnotherSecret() throws Exception {
        long old = NOW.getEpochSecond() - 3_600;
        String moved = sign(SECRET, old, BODY).replace("t=" + old, "t=" + NOW.getEpochSecond());
        String forged = sign("whsec_other", NOW.getEpochSecond(), BODY);

        assertThatThrownBy(() -> verifier.verify(moved, bytes(BODY), NOW))
                .isInstanceOf(InvalidSignatureException.class)
                .hasMessage("signature does not match");
        assertThatThrownBy(() -> verifier.verify(forged, bytes(BODY), NOW))
                .isInstanceOf(InvalidSignatureException.class)
                .hasMessage("signature does not match");
    }

    @Test
    void refusesAMissingOrMalformedHeader() {
        for (String header : new String[] {"", "t=1", "v1=00", "t=x,v1=00", "t=1,v1=zz"}) {
            assertThatThrownBy(() -> verifier.verify(header, bytes(BODY), NOW))
                    .isInstanceOf(InvalidSignatureException.class);
        }
        assertThatThrownBy(() -> verifier.verify(null, bytes(BODY), NOW)).isInstanceOf(InvalidSignatureException.class);
    }
}
