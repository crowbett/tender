package io.github.crowbett.tender.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import tools.jackson.databind.json.JsonMapper;

/** Which of the provider's answers count as a refusal, and which leave the outcome of a call unknown. */
class ProviderErrorsTest {

    private final ProviderErrors errors =
            new ProviderErrors(JsonMapper.builder().build());
    private final MockClientHttpRequest request =
            new MockClientHttpRequest(HttpMethod.POST, URI.create("http://provider/v1/authorizations/a1/refunds"));

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 422})
    void aProblemThatSaysTheProviderDidNothingIsARefusal(int status) {
        var response = problem(status, "refund-exceeds-captured");

        assertThatThrownBy(() -> errors.raise(request, response))
                .isInstanceOfSatisfying(
                        ProviderRejectedException.class,
                        e -> assertThat(e.problem()).isEqualTo("refund-exceeds-captured"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"authorization-expired", "invalid-state", "not-captured"})
    void aConflictWithTheAuthorisationsStateIsARefusal(String name) {
        var response = problem(409, name);

        assertThatThrownBy(() -> errors.raise(request, response))
                .isInstanceOfSatisfying(
                        ProviderRejectedException.class,
                        e -> assertThat(e.is(name)).isTrue());
    }

    /** Such as a provider saying the same key is still being processed by an earlier request. */
    @ParameterizedTest
    @ValueSource(strings = {"idempotency-key-in-use", "request-in-progress", "conflict"})
    void anyOtherConflictLeavesTheOutcomeUnknown(String name) {
        var response = problem(409, name);

        assertThatThrownBy(() -> errors.raise(request, response)).isInstanceOf(ProviderUnavailableException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 408, 429, 500, 502, 503})
    void anythingElseLeavesTheOutcomeUnknown(int status) {
        var response = problem(status, "whatever");

        assertThatThrownBy(() -> errors.raise(request, response)).isInstanceOf(ProviderUnavailableException.class);
    }

    private static MockClientHttpResponse problem(int status, String name) {
        String body = "{\"type\":\"/problems/" + name + "\",\"detail\":\"no\"}";
        return new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), HttpStatus.valueOf(status));
    }
}
