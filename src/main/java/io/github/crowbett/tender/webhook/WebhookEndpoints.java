package io.github.crowbett.tender.webhook;

import io.github.crowbett.tender.shared.DomainException;
import io.github.crowbett.tender.shared.ProblemType;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Each merchant's webhook endpoint: where its events go and the secret they are signed with. */
@Component
class WebhookEndpoints {

    record Endpoint(UUID merchantId, URI url, String secret) {}

    /** An endpoint URL tender will not send to. */
    static final class InvalidUrl extends DomainException {

        InvalidUrl(String detail) {
            super(ProblemType.INVALID_WEBHOOK_URL, detail);
        }
    }

    private final JdbcClient jdbc;
    private final WebhookProperties properties;

    WebhookEndpoints(JdbcClient jdbc, WebhookProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /**
     * Sets the merchant's endpoint and gives it a new secret, which is returned only here: registering again rotates
     * it. Events not yet delivered go to the new endpoint, signed with the new secret.
     */
    @Transactional
    Endpoint register(UUID merchantId, String requested, Instant at) {
        URI url = parse(requested);
        String secret = WebhookSignature.newSecret();
        jdbc.sql("""
                        insert into webhook_endpoint (merchant_id, url, secret, created_at, updated_at)
                        values (:merchant, :url, :secret, :at, :at)
                        on conflict (merchant_id) do update
                            set url = excluded.url, secret = excluded.secret, updated_at = excluded.updated_at
                        """)
                .param("merchant", merchantId)
                .param("url", url.toString())
                .param("secret", secret)
                .param("at", at.atOffset(ZoneOffset.UTC))
                .update();
        return new Endpoint(merchantId, url, secret);
    }

    @Transactional(readOnly = true)
    Optional<Endpoint> find(UUID merchantId) {
        return jdbc.sql("select merchant_id, url, secret from webhook_endpoint where merchant_id = ?")
                .param(merchantId)
                .query((rs, n) -> new Endpoint(
                        rs.getObject("merchant_id", UUID.class),
                        URI.create(rs.getString("url")),
                        rs.getString("secret")))
                .optional();
    }

    /**
     * An absolute http(s) URL with a host and no credentials in it, and https unless turned off. The URL is the
     * merchant's own; a deployment that must also keep merchants off its private network would resolve and check the
     * address at delivery time.
     */
    private URI parse(String requested) {
        URI url;
        try {
            url = new URI(requested);
        } catch (URISyntaxException e) {
            throw new InvalidUrl("the webhook URL is not a valid URL");
        }
        String scheme = url.getScheme();
        if (scheme == null || !(scheme.equals("https") || scheme.equals("http")) || url.getHost() == null) {
            throw new InvalidUrl("the webhook URL must be an absolute http or https URL");
        }
        if (url.getUserInfo() != null) {
            throw new InvalidUrl("the webhook URL must not contain credentials");
        }
        if (properties.requireHttps() && !scheme.equals("https")) {
            throw new InvalidUrl("the webhook URL must use https");
        }
        return url;
    }
}
