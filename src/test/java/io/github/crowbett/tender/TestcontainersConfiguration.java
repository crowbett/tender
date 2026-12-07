package io.github.crowbett.tender;

import java.time.Duration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Tender's own Postgres, plus the released settle image it is pinned to and the Postgres and Kafka settle needs. Tender
 * talks to settle only as any client would: over HTTP with its own OAuth2 client, and by reading settle's topics.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    /** The settle release tender is tested against. Bumping it is the contract check. */
    public static final String SETTLE_IMAGE = "ghcr.io/crowbett/settle:0.2.0";

    public static final String TENDER_CLIENT_SECRET = "tender-test-secret";
    /** A second settle client standing in for a bank, to fund wallets: tender itself cannot mint money. */
    public static final String BANK_CLIENT_ID = "bank";

    public static final String BANK_CLIENT_SECRET = "bank-test-secret";

    private static final String KAFKA_LISTENER = "kafka:19092";

    @Bean
    Network settleNetwork() {
        return Network.newNetwork();
    }

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));
    }

    /** Tender reads settle's events from the host; settle writes them from inside the network. */
    @Bean
    @ServiceConnection
    KafkaContainer kafkaContainer(Network settleNetwork) {
        return new KafkaContainer(DockerImageName.parse("apache/kafka-native:4.4.0"))
                .withNetwork(settleNetwork)
                .withListener(KAFKA_LISTENER);
    }

    @Bean
    PostgreSQLContainer settlePostgresContainer(Network settleNetwork) {
        return new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
                .withNetwork(settleNetwork)
                .withNetworkAliases("settle-db")
                .withDatabaseName("settle")
                .withUsername("settle")
                .withPassword("settle");
    }

    @Bean
    GenericContainer<?> settleContainer(
            Network settleNetwork, PostgreSQLContainer settlePostgresContainer, KafkaContainer kafkaContainer) {
        return new GenericContainer<>(DockerImageName.parse(SETTLE_IMAGE))
                .withNetwork(settleNetwork)
                .dependsOn(settlePostgresContainer, kafkaContainer)
                .withExposedPorts(8080)
                .withEnv("SPRING_DATASOURCE_URL", "jdbc:postgresql://settle-db:5432/settle")
                .withEnv("SPRING_DATASOURCE_USERNAME", "settle")
                .withEnv("SPRING_DATASOURCE_PASSWORD", "settle")
                .withEnv("SPRING_KAFKA_BOOTSTRAP_SERVERS", KAFKA_LISTENER)
                .withEnv("SETTLE_SECURITY_CLIENTS_TENDER_SECRET", TENDER_CLIENT_SECRET)
                .withEnv("SETTLE_SECURITY_CLIENTS_TENDER_SCOPES", "accounts:read,accounts:write,transfers:write")
                .withEnv("SETTLE_SECURITY_CLIENTS_BANK_SECRET", BANK_CLIENT_SECRET)
                .withEnv("SETTLE_SECURITY_CLIENTS_BANK_SCOPES", "accounts:read,accounts:write,transfers:write,admin")
                // Expire holds within a second of their timeout, so expiry tests wait briefly.
                .withEnv("SETTLE_PENDING_TRANSFERS_EXPIRY_INTERVAL", "PT0.5S")
                .waitingFor(Wait.forHttp("/actuator/health/readiness")
                        .forStatusCode(200)
                        // The image is amd64; on an arm machine it starts under emulation.
                        .withStartupTimeout(Duration.ofMinutes(4)));
    }

    static String settleBaseUrl(GenericContainer<?> settleContainer) {
        return "http://" + settleContainer.getHost() + ":" + settleContainer.getMappedPort(8080);
    }

    @Bean
    DynamicPropertyRegistrar settleProperties(GenericContainer<?> settleContainer) {
        return registry -> {
            registry.add("tender.settle.base-url", () -> settleBaseUrl(settleContainer));
            registry.add("spring.security.oauth2.client.registration.settle.client-secret", () -> TENDER_CLIENT_SECRET);
        };
    }
}
