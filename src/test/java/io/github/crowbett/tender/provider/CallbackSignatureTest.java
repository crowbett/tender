package io.github.crowbett.tender.provider;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CallbackSignatureTest {

    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");
    private static final byte[] BODY = "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);

    private final CallbackSignature signature = new CallbackSignature("secret", Duration.ofMinutes(5));

    private String header(long timestamp, byte[] body) {
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(signature.hmac(timestamp, body));
    }

    @Test
    void aBodySignedWithTheSecretWithinTheWindowIsAccepted() {
        long fourMinutesAgo = NOW.minus(Duration.ofMinutes(4)).getEpochSecond();

        assertThatCode(() -> signature.verify(header(fourMinutesAgo, BODY), BODY, NOW))
                .doesNotThrowAnyException();
    }

    @Test
    void aGenuineSignatureOutsideTheWindowIsRefused() {
        long sixMinutesAgo = NOW.minus(Duration.ofMinutes(6)).getEpochSecond();
        long sixMinutesAhead = NOW.plus(Duration.ofMinutes(6)).getEpochSecond();

        assertThatThrownBy(() -> signature.verify(header(sixMinutesAgo, BODY), BODY, NOW))
                .isInstanceOf(CallbackRejectedException.class)
                .hasMessageContaining("window");
        assertThatThrownBy(() -> signature.verify(header(sixMinutesAhead, BODY), BODY, NOW))
                .isInstanceOf(CallbackRejectedException.class)
                .hasMessageContaining("window");
    }

    @Test
    void aChangedBodyOrAnotherSecretIsRefused() {
        long now = NOW.getEpochSecond();
        byte[] changed = "{\"id\":\"evt_2\"}".getBytes(StandardCharsets.UTF_8);
        CallbackSignature other = new CallbackSignature("another-secret", Duration.ofMinutes(5));

        assertThatThrownBy(() -> signature.verify(header(now, BODY), changed, NOW))
                .isInstanceOf(CallbackRejectedException.class)
                .hasMessageContaining("does not match");
        assertThatThrownBy(() -> other.verify(header(now, BODY), BODY, NOW))
                .isInstanceOf(CallbackRejectedException.class)
                .hasMessageContaining("does not match");
    }

    @Test
    void theTimestampIsSignedSoMovingItBreaksTheSignature() {
        long now = NOW.getEpochSecond();
        String genuine = header(now - 600, BODY);
        String moved = genuine.replace("t=" + (now - 600), "t=" + now);

        assertThatThrownBy(() -> signature.verify(moved, BODY, NOW))
                .isInstanceOf(CallbackRejectedException.class)
                .hasMessageContaining("does not match");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "v1=abcd", "t=1765108800", "t=soon,v1=abcd", "t=1765108800,v1=not-hex", "garbage"})
    void aMissingOrMalformedHeaderIsRefused(String header) {
        assertThatThrownBy(() -> signature.verify(header, BODY, NOW)).isInstanceOf(CallbackRejectedException.class);
        assertThatThrownBy(() -> signature.verify(null, BODY, NOW)).isInstanceOf(CallbackRejectedException.class);
    }
}
