package io.github.crowbett.tender.webhook;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Webhook signatures: {@code Tender-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256 of "t." + body>}, keyed with the
 * merchant's endpoint secret. Signing the timestamp with the body lets the merchant refuse a captured webhook replayed
 * later; the verifier sample in {@code verifier/} shows how.
 */
final class WebhookSignature {

    static final String HEADER = "Tender-Signature";
    static final String EVENT_ID = "Tender-Event-Id";

    private static final SecureRandom RANDOM = new SecureRandom();

    private WebhookSignature() {}

    static String header(String secret, long timestamp, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
            return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }

    /** A new endpoint secret: 32 random bytes. */
    static String newSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
