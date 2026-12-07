package io.github.crowbett.webhookverifier;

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
 * Verifies a webhook from tender before the merchant acts on it. Tender signs each delivery with the endpoint's secret:
 *
 * <pre>
 * Tender-Signature: t=&lt;unix seconds&gt;,v1=&lt;hex HMAC-SHA256 of "&lt;t&gt;." + raw body&gt;
 * </pre>
 *
 * <p>Verify the raw bytes as they arrived, before parsing them: re-serialising the JSON changes them. The timestamp is
 * signed with the body, so refusing an old one stops a captured webhook from being replayed later. The comparison takes
 * the same time however many bytes match. Tender delivers at least once, so deduplicate by the event's {@code id} (also
 * in the {@code Tender-Event-Id} header) after verifying.
 */
public final class WebhookVerifier {

    public static final String SIGNATURE_HEADER = "Tender-Signature";

    /** Thrown for a webhook that may not come from tender: answer it with a 4xx and ignore it. */
    public static final class InvalidSignatureException extends Exception {

        private static final long serialVersionUID = 1L;

        InvalidSignatureException(String message) {
            super(message);
        }
    }

    private final byte[] secret;
    private final Duration tolerance;

    /**
     * @param secret the secret tender returned when the endpoint was registered
     * @param tolerance how far the signed timestamp may be from now; five minutes allows for clock skew and retries
     */
    public WebhookVerifier(String secret, Duration tolerance) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.tolerance = tolerance;
    }

    /** Returns normally if {@code header} is tender's signature of {@code body}, made within the tolerance of now. */
    public void verify(@Nullable String header, byte[] body, Instant now) throws InvalidSignatureException {
        if (header == null) {
            throw new InvalidSignatureException("missing " + SIGNATURE_HEADER + " header");
        }
        Long timestamp = null;
        byte[] signature = null;
        for (String part : header.split(",", -1)) {
            String[] pair = part.trim().split("=", 2);
            if (pair.length != 2) {
                continue;
            }
            try {
                switch (pair[0]) {
                    case "t" -> timestamp = Long.parseLong(pair[1]);
                    case "v1" -> signature = HexFormat.of().parseHex(pair[1]);
                    default -> {
                        // A later scheme tender may add; ignored until this verifier knows it.
                    }
                }
            } catch (IllegalArgumentException e) {
                throw new InvalidSignatureException("malformed " + SIGNATURE_HEADER + " header");
            }
        }
        if (timestamp == null || signature == null) {
            throw new InvalidSignatureException("malformed " + SIGNATURE_HEADER + " header");
        }
        if (Duration.between(Instant.ofEpochSecond(timestamp), now).abs().compareTo(tolerance) > 0) {
            throw new InvalidSignatureException("timestamp outside the tolerance");
        }
        if (!MessageDigest.isEqual(signature, hmac(timestamp, body))) {
            throw new InvalidSignatureException("signature does not match");
        }
    }

    private byte[] hmac(long timestamp, byte[] body) {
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
