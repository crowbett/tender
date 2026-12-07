package io.github.crowbett.tender.provider;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.Nullable;

/**
 * Checks a callback's signature header, {@code t=<unix seconds>,v1=<hex HMAC-SHA256 of "t." + body>}. The timestamp is
 * signed with the body, so a captured callback replayed outside the tolerance is refused even though its signature is
 * genuine. The comparison takes the same time however many bytes match, so it leaks nothing about the expected value.
 */
final class CallbackSignature {

    static final String HEADER = "Cardsim-Signature";

    private final byte[] secret;
    private final Duration tolerance;

    CallbackSignature(String secret, Duration tolerance) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.tolerance = tolerance;
    }

    /** Throws {@link CallbackRejectedException} unless {@code header} signs {@code body} within the tolerance. */
    void verify(@Nullable String header, byte[] body, Instant now) {
        if (header == null) {
            throw new CallbackRejectedException("the callback is not signed");
        }
        Long timestamp = null;
        byte[] signature = null;
        for (String part : header.split(",", -1)) {
            int equals = part.indexOf('=');
            if (equals < 0) {
                continue;
            }
            String name = part.substring(0, equals).trim();
            String value = part.substring(equals + 1).trim();
            try {
                if (name.equals("t")) {
                    timestamp = Long.parseLong(value);
                } else if (name.equals("v1")) {
                    signature = HexFormat.of().parseHex(value);
                }
            } catch (IllegalArgumentException e) {
                throw new CallbackRejectedException("the callback's signature header is malformed");
            }
        }
        if (timestamp == null || signature == null) {
            throw new CallbackRejectedException("the callback's signature header is malformed");
        }
        Duration age = Duration.between(Instant.ofEpochSecond(timestamp), now).abs();
        if (age.compareTo(tolerance) > 0) {
            throw new CallbackRejectedException("the callback's timestamp is outside the " + tolerance + " window");
        }
        if (!MessageDigest.isEqual(signature, hmac(timestamp, body))) {
            throw new CallbackRejectedException("the callback's signature does not match");
        }
    }

    byte[] hmac(long timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }
}
