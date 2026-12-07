package io.github.crowbett.tender;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.DisposableBean;
import org.testcontainers.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Where the provider simulator, in its container, sends its signed callbacks during the tests. It only collects them:
 * a test hands the ones it wants to tender, exactly as the simulator sent them, so callbacks never race other tests.
 */
public final class CallbackInbox implements DisposableBean {

    /** One callback as it arrived: the body the signature covers (UTF-8 JSON), and the signature header. */
    public record Callback(String raw, String signature, JsonNode event) {

        public byte[] body() {
            return raw.getBytes(StandardCharsets.UTF_8);
        }

        public String type() {
            return event.path("type").asString();
        }

        public String reference() {
            return event.path("reference").asString();
        }
    }

    private final HttpServer server;
    private final JsonMapper json;
    private final List<Callback> received = new ArrayList<>();

    CallbackInbox(JsonMapper json) throws IOException {
        this.json = json;
        this.server = HttpServer.create(new InetSocketAddress(0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/callbacks", exchange -> {
            byte[] body;
            try (InputStream in = exchange.getRequestBody()) {
                body = in.readAllBytes();
            }
            String signature = exchange.getRequestHeaders().getFirst("Cardsim-Signature");
            synchronized (received) {
                received.add(new Callback(
                        new String(body, StandardCharsets.UTF_8),
                        signature == null ? "" : signature,
                        this.json.readTree(body)));
                received.notifyAll();
            }
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        Testcontainers.exposeHostPorts(server.getAddress().getPort());
    }

    /** The URL a container uses to reach the inbox. */
    public String url() {
        return "http://host.testcontainers.internal:" + server.getAddress().getPort() + "/callbacks";
    }

    /** Waits up to ten seconds for a callback of {@code type} about the authorisation with tender's {@code reference}. */
    public Callback await(String reference, String type) {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        synchronized (received) {
            while (true) {
                for (Callback callback : received) {
                    if (callback.reference().equals(reference)
                            && callback.type().equals(type)) {
                        return callback;
                    }
                }
                long wait = Duration.between(Instant.now(), deadline).toMillis();
                if (wait <= 0) {
                    throw new AssertionError("no " + type + " callback for " + reference + " within ten seconds");
                }
                try {
                    received.wait(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("interrupted waiting for a callback", e);
                }
            }
        }
    }

    @Override
    public void destroy() {
        server.stop(0);
    }
}
