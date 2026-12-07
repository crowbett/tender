package io.github.crowbett.tender;

import java.util.Arrays;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.testcontainers.Testcontainers;

/**
 * Runs tender locally ({@code ./gradlew bootTestRun}) against the pinned settle image and the card simulator, with
 * Postgres and Kafka, all in containers, and a well-known operator key for trying the API.
 */
public class TestTenderApplication {

    /** For local runs only; never configure a published key anywhere else. */
    static final String DEMO_OPERATOR_KEY = "tk_demooperator_demo-operator-secret";

    public static void main(String[] args) {
        String[] withKey = Stream.concat(
                        Stream.of("--tender.security.operator-key=" + DEMO_OPERATOR_KEY), Arrays.stream(args))
                .toArray(String[]::new);
        SpringApplication.from(TenderApplication::main)
                .with(TestcontainersConfiguration.class, LocalCallbacks.class)
                .run(withKey);
    }

    /** The simulator's callbacks reach this tender, as a real provider's would, not the tests' inbox. */
    @TestConfiguration(proxyBeanMethods = false)
    static class LocalCallbacks {

        @Bean
        @Primary
        TestcontainersConfiguration.CallbackTarget tenderItself(@Value("${server.port}") int port) {
            Testcontainers.exposeHostPorts(port);
            return () -> "http://host.testcontainers.internal:" + port + "/api/v1/provider/callbacks";
        }
    }
}
