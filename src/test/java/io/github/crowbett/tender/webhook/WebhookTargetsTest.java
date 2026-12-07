package io.github.crowbett.tender.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;

/** Tender sends webhooks only to public addresses, so a merchant's URL cannot reach into tender's own network. */
class WebhookTargetsTest {

    private final WebhookTargets publicOnly = new WebhookTargets(properties(false));

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://127.0.0.1/hook",
                "http://127.255.0.9/hook",
                "http://10.1.2.3/hook",
                "http://172.16.0.1/hook",
                "http://172.31.255.254/hook",
                "http://192.168.1.10/hook",
                "http://169.254.169.254/latest/meta-data",
                "http://100.64.0.1/hook",
                "http://0.0.0.0/hook",
                "http://224.0.0.1/hook",
                "http://255.255.255.255/hook",
                "http://[::1]/hook",
                "http://[::]/hook",
                "http://[fd00::1]/hook",
                "http://[fe80::1]/hook",
                "http://[::ffff:127.0.0.1]/hook",
                "http://[64:ff9b::a00:1]/hook",
                "http://localhost/hook"
            })
    void addressesThatAreNotPublicAreRefused(String url) {
        assertThat(publicOnly.refusal(URI.create(url))).contains("the webhook URL's host is not a public address");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://1.1.1.1/hook",
                "https://172.32.0.1/hook",
                "https://100.128.0.1/hook",
                "https://[2606:4700:4700::1111]/hook"
            })
    void publicAddressesAreAllowed(String url) {
        assertThat(publicOnly.refusal(URI.create(url))).isEmpty();
    }

    @Test
    void aHostThatDoesNotResolveIsRefused() {
        // .invalid never resolves (RFC 2606).
        assertThat(publicOnly.refusal(URI.create("https://hooks.example.invalid/hook")))
                .contains("the webhook URL's host does not resolve");
    }

    @Test
    void localDevelopmentMayAllowPrivateNetworks() {
        WebhookTargets anywhere = new WebhookTargets(properties(true));

        assertThat(anywhere.refusal(URI.create("http://127.0.0.1:8080/hook"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:1/hook", "http://localhost:1/hook", "http://[::1]:1/hook"})
    void aRequestToAnAddressThatIsNotPublicIsNeverSent(String url) {
        assertThatThrownBy(() -> post(publicOnly, url))
                .hasRootCauseInstanceOf(WebhookTargets.NotPublicAddressException.class);
    }

    @Test
    void aNameThatTurnsPrivateAfterTheCheckIsRefusedWhenConnecting() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            // DNS rebinding: the name answers with a public address when checked and loopback when connected to.
            AtomicInteger lookups = new AtomicInteger();
            WebhookTargets rebinding = new WebhookTargets(
                    properties(false),
                    host -> lookups.getAndIncrement() == 0
                            ? new InetAddress[] {InetAddress.ofLiteral("1.1.1.1")}
                            : new InetAddress[] {InetAddress.getLoopbackAddress()});
            String url = "http://hooks.rebinding.test:" + server.getAddress().getPort() + "/hook";

            assertThat(rebinding.refusal(URI.create(url))).isEmpty();
            assertThatThrownBy(() -> post(rebinding, url))
                    .hasRootCauseInstanceOf(WebhookTargets.NotPublicAddressException.class);
            assertThat(requests).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void localDevelopmentMayConnectToPrivateNetworks() {
        assertThatThrownBy(() -> post(new WebhookTargets(properties(true)), "http://127.0.0.1:1/hook"))
                .hasRootCauseInstanceOf(ConnectException.class);
    }

    private static void post(WebhookTargets targets, String url) {
        RestClient.builder()
                .requestFactory(targets.requestFactory().build())
                .build()
                .post()
                .uri(url)
                .retrieve()
                .toBodilessEntity();
    }

    static WebhookProperties properties(boolean allowPrivateNetworks) {
        return new WebhookProperties(
                Duration.ofSeconds(2),
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
                Duration.ofHours(6),
                20,
                Duration.ofMinutes(1),
                20,
                true,
                allowPrivateNetworks);
    }
}
