package io.github.crowbett.tender;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.DisposableBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Merchant webhook endpoints for the tests, in the test JVM. Each test takes its own endpoint and can tell it how to
 * answer its next deliveries: fail with a 500, or stall before answering. It records every delivery it receives,
 * including those it then fails, with the raw body the signature covers.
 */
public final class WebhookReceiver implements DisposableBean {

    /** A delivery as it arrived. */
    public record Delivery(
            String raw,
            @Nullable String signature,
            @Nullable String eventId,
            JsonNode event) {

        public byte[] body() {
            return raw.getBytes(StandardCharsets.UTF_8);
        }

        public String type() {
            return event.path("type").asString();
        }

        public String id() {
            return event.path("id").asString();
        }
    }

    private sealed interface Answer {}

    private record Fail(int status) implements Answer {}

    private record Stall(long millis) implements Answer {}

    private final HttpServer server;
    private final JsonMapper json;
    private final Map<String, List<Delivery>> received = new ConcurrentHashMap<>();
    private final Map<String, Deque<Answer>> answers = new ConcurrentHashMap<>();

    WebhookReceiver(JsonMapper json) throws IOException {
        this.json = json;
        this.server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/hooks/", exchange -> {
            String name = exchange.getRequestURI().getPath().substring("/hooks/".length());
            byte[] body;
            try (InputStream in = exchange.getRequestBody()) {
                body = in.readAllBytes();
            }
            String raw = new String(body, StandardCharsets.UTF_8);
            received.computeIfAbsent(name, n -> java.util.Collections.synchronizedList(new ArrayList<>()))
                    .add(new Delivery(
                            raw,
                            exchange.getRequestHeaders().getFirst("Tender-Signature"),
                            exchange.getRequestHeaders().getFirst("Tender-Event-Id"),
                            this.json.readTree(raw)));
            Answer answer = next(name);
            int status = 204;
            if (answer instanceof Fail fail) {
                status = fail.status();
            } else if (answer instanceof Stall stall) {
                try {
                    Thread.sleep(stall.millis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            try {
                exchange.sendResponseHeaders(status, -1);
            } catch (IOException e) {
                // The caller gave up waiting, as a stalled endpoint's caller should.
            }
            exchange.close();
        });
        server.start();
    }

    /** A new endpoint that answers 204 until told otherwise. */
    public String newEndpoint() {
        return "http://localhost:" + server.getAddress().getPort() + "/hooks/" + UUID.randomUUID();
    }

    /** The URL of a port nothing listens on, so a delivery's connection is refused. */
    public static String nowhere() {
        return "http://localhost:1/hooks/" + UUID.randomUUID();
    }

    /** Makes the endpoint's next {@code times} deliveries fail with {@code status}. */
    public void fail(String endpoint, int times, int status) {
        queue(endpoint, times, new Fail(status));
    }

    /** Makes the endpoint wait {@code millis} before answering its next {@code times} deliveries. */
    public void stall(String endpoint, int times, long millis) {
        queue(endpoint, times, new Stall(millis));
    }

    public List<Delivery> received(String endpoint) {
        List<Delivery> deliveries = received.get(name(endpoint));
        if (deliveries == null) {
            return List.of();
        }
        synchronized (deliveries) {
            return List.copyOf(deliveries);
        }
    }

    private void queue(String endpoint, int times, Answer answer) {
        Deque<Answer> queue = answers.computeIfAbsent(name(endpoint), n -> new ArrayDeque<>());
        synchronized (queue) {
            for (int i = 0; i < times; i++) {
                queue.add(answer);
            }
        }
    }

    private @Nullable Answer next(String name) {
        Deque<Answer> queue = answers.get(name);
        if (queue == null) {
            return null;
        }
        synchronized (queue) {
            return queue.poll();
        }
    }

    private static String name(String endpoint) {
        return endpoint.substring(endpoint.lastIndexOf('/') + 1);
    }

    @Override
    public void destroy() {
        server.stop(0);
    }
}
