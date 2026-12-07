package io.github.crowbett.tender.settle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import tools.jackson.databind.json.JsonMapper;

/** Which of settle's answers count as a refusal, and which leave the outcome of a call unknown. */
class SettleErrorsTest {

    private final SettleErrors errors = new SettleErrors(JsonMapper.builder().build());
    private final MockClientHttpRequest request =
            new MockClientHttpRequest(HttpMethod.POST, URI.create("http://settle/api/v1/transfers"));

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 409, 422})
    void aProblemThatSaysSettleDidNothingIsARefusal(int status) {
        var response = problem(status, """
                {"type":"/problems/insufficient-funds","detail":"no","resolutionType":"POST"}""");

        assertThatThrownBy(() -> errors.raise(request, response))
                .isInstanceOfSatisfying(SettleRejectedException.class, e -> {
                    assertThat(e.problem()).isEqualTo("insufficient-funds");
                    assertThat(e.property("resolutionType")).isEqualTo("POST");
                });
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 408, 429, 500, 503})
    void anythingElseLeavesTheOutcomeUnknown(int status) {
        var response = problem(status, """
                {"type":"/problems/whatever"}""");

        assertThatThrownBy(() -> errors.raise(request, response)).isInstanceOf(SettleUnavailableException.class);
    }

    @Test
    void aMalformedProblemTypeFallsBackToTheStatus() {
        var response = problem(409, """
                {"type":"not a uri ^"}""");

        assertThatThrownBy(() -> errors.raise(request, response))
                .isInstanceOfSatisfying(
                        SettleRejectedException.class,
                        e -> assertThat(e.problem()).isEqualTo("409"));
    }

    private static MockClientHttpResponse problem(int status, String body) {
        return new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), HttpStatus.valueOf(status));
    }
}
