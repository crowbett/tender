package io.github.crowbett.tender.provider;

import java.io.IOException;
import java.net.URI;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpResponse;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns the provider's error responses into exceptions. A 400, 404 or 422 problem means it refused and did nothing, and
 * so does a 409 naming a state the authorisation is in. Anything else leaves the outcome unknown, so the call is retried
 * or the provider asked, never recorded as a refusal: that includes any other 409, which is how providers answer a
 * request whose key is still being processed by an earlier one.
 */
final class ProviderErrors {

    private static final Set<Integer> REFUSALS = Set.of(400, 404, 422);
    private static final Set<String> CONFLICT_REFUSALS =
            Set.of("authorization-expired", "invalid-state", "not-captured");

    private final JsonMapper json;

    ProviderErrors(JsonMapper json) {
        this.json = json;
    }

    void raise(HttpRequest request, ClientHttpResponse response) throws IOException {
        int status = response.getStatusCode().value();
        String call = request.getMethod() + " " + request.getURI().getPath();
        if (!REFUSALS.contains(status) && status != 409) {
            throw new ProviderUnavailableException(call + " failed with " + status);
        }
        JsonNode problem = readProblem(response);
        String type = problem == null ? "" : problem.path("type").asString("");
        String detail = problem == null ? null : problem.path("detail").asString(null);
        String name = lastSegment(type, status);
        if (status == 409 && !CONFLICT_REFUSALS.contains(name)) {
            throw new ProviderUnavailableException(call + " failed with 409 " + name);
        }
        throw new ProviderRejectedException(status, name, detail);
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
