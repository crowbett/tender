package io.github.crowbett.tender.settle;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpResponse;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns settle's error responses into exceptions. A 400, 404, 409 or 422 problem means settle refused and did nothing;
 * anything else (a 5xx, or a 401, 403, 408 or 429 that says nothing about the request itself) leaves the outcome
 * unknown, so the call is repeated rather than recorded as declined.
 */
final class SettleErrors {

    private static final Set<Integer> REFUSALS = Set.of(400, 404, 409, 422);

    private final JsonMapper json;

    SettleErrors(JsonMapper json) {
        this.json = json;
    }

    void raise(HttpRequest request, ClientHttpResponse response) throws IOException {
        int status = response.getStatusCode().value();
        String call = request.getMethod() + " " + request.getURI().getPath();
        if (!REFUSALS.contains(status)) {
            throw new SettleUnavailableException(call + " failed with " + status);
        }
        JsonNode problem = readProblem(response);
        String type = problem == null ? "" : problem.path("type").asString("");
        String detail = problem == null ? null : problem.path("detail").asString(null);
        Map<String, Object> properties = new LinkedHashMap<>();
        if (problem != null) {
            problem.properties().forEach(member -> {
                if (member.getValue().isValueNode()) {
                    properties.put(member.getKey(), member.getValue().asString());
                }
            });
        }
        throw new SettleRejectedException(status, lastSegment(type, status), detail, properties);
    }

    private @Nullable JsonNode readProblem(ClientHttpResponse response) throws IOException {
        try {
            return json.readTree(response.getBody());
        } catch (JacksonException e) {
            return null;
        }
    }

    private static String lastSegment(String type, int status) {
        String path;
        try {
            path = type.isEmpty() ? "" : URI.create(type).getPath();
        } catch (IllegalArgumentException e) {
            path = "";
        }
        if (path == null || path.isEmpty()) {
            return String.valueOf(status);
        }
        return path.substring(path.lastIndexOf('/') + 1);
    }
}
