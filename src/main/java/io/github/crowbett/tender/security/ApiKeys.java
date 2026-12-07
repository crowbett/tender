package io.github.crowbett.tender.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Issues and checks API keys of the form {@code tk_<prefix>_<secret>}. The prefix finds the key; the secret is stored
 * only as its SHA-256 hash, compared in constant time, so a database leak does not leak usable keys.
 */
@Component
public class ApiKeys {

    static final String SCHEME = "tk_";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient jdbc;
    private final Clock clock;

    ApiKeys(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Issues a key for {@code merchantId}, or an operator key when it is null, in the caller's transaction. The returned
     * key is the only copy of its secret.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public String issue(@Nullable UUID merchantId) {
        String prefix = HexFormat.of().formatHex(randomBytes(6));
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32));
        store(prefix, secret, merchantId);
        return SCHEME + prefix + "_" + secret;
    }

    /** Records a key whose value is configured outside tender, such as a bootstrap operator key; returns false if known. */
    @Transactional
    boolean register(String key, @Nullable UUID merchantId) {
        ParsedKey parsed = parse(key).orElseThrow(() -> new IllegalArgumentException("not a tender API key"));
        boolean known = jdbc.sql("select count(*) from api_key where prefix = ?")
                        .param(parsed.prefix())
                        .query(Long.class)
                        .single()
                > 0;
        if (!known) {
            store(parsed.prefix(), parsed.secret(), merchantId);
        }
        return !known;
    }

    /** The caller holding {@code key}, if it is a live key. */
    @Transactional(readOnly = true)
    Optional<Caller> authenticate(String key) {
        Optional<ParsedKey> parsed = parse(key);
        if (parsed.isEmpty()) {
            return Optional.empty();
        }
        byte[] presented = sha256(parsed.get().secret());
        return jdbc.sql("""
                        select id, secret_hash, merchant_id from api_key
                        where prefix = ? and revoked_at is null
                        """)
                .param(parsed.get().prefix())
                .query((rs, n) -> MessageDigest.isEqual(rs.getBytes("secret_hash"), presented)
                        ? Optional.of(
                                new Caller(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class)))
                        : Optional.<Caller>empty())
                .optional()
                .flatMap(caller -> caller);
    }

    private void store(String prefix, String secret, @Nullable UUID merchantId) {
        jdbc.sql("""
                        insert into api_key (id, prefix, secret_hash, merchant_id, created_at)
                        values (:id, :prefix, :hash, :merchant, :at)
                        """)
                .param("id", UUID.randomUUID())
                .param("prefix", prefix)
                .param("hash", sha256(secret))
                .param("merchant", merchantId)
                .param("at", clock.instant().atOffset(ZoneOffset.UTC))
                .update();
    }

    private static Optional<ParsedKey> parse(String key) {
        if (!key.startsWith(SCHEME)) {
            return Optional.empty();
        }
        String rest = key.substring(SCHEME.length());
        int separator = rest.indexOf('_');
        if (separator <= 0 || separator == rest.length() - 1 || separator > 16) {
            return Optional.empty();
        }
        return Optional.of(new ParsedKey(rest.substring(0, separator), rest.substring(separator + 1)));
    }

    private static byte[] sha256(String secret) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JVM has SHA-256", e);
        }
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private record ParsedKey(String prefix, String secret) {}
}
