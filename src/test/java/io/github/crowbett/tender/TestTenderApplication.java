package io.github.crowbett.tender;

import java.util.Arrays;
import java.util.stream.Stream;
import org.springframework.boot.SpringApplication;

/**
 * Runs tender locally ({@code ./gradlew bootTestRun}) against the pinned settle image, with Postgres and Kafka, all in
 * containers, and a well-known operator key for trying the API.
 */
public class TestTenderApplication {

    /** For local runs only; never configure a published key anywhere else. */
    static final String DEMO_OPERATOR_KEY = "tk_demooperator_demo-operator-secret";

    public static void main(String[] args) {
        String[] withKey = Stream.concat(
                        Stream.of("--tender.security.operator-key=" + DEMO_OPERATOR_KEY), Arrays.stream(args))
                .toArray(String[]::new);
        SpringApplication.from(TenderApplication::main)
                .with(TestcontainersConfiguration.class)
                .run(withKey);
    }
}
