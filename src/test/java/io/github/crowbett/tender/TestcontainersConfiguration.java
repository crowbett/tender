package io.github.crowbett.tender;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.toxiproxy.ToxiproxyContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tender's own Postgres, plus the released settle image it is pinned to and the Postgres and Kafka settle needs. Tender
 * talks to settle only as any client would: over HTTP with its own OAuth2 client, through a proxy a test can cut (see
 * {@link SettleOutage}), and by reading settle's topics. The card provider is the simulator, built from this repository
 * into an image.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    /** The settle release tender is tested against. Bumping it is the contract check. */
    public static final String SETTLE_IMAGE = "ghcr.io/crowbett/settle:0.3.0";

    public static final String TENDER_CLIENT_SECRET = "tender-test-secret";
    /** A second settle client standing in for a bank, to fund wallets: tender itself cannot mint money. */
    public static final String BANK_CLIENT_ID = "bank";

    public static final String BANK_CLIENT_SECRET = "bank-test-secret";

    public static final String PROVIDER_API_KEY = "provider-test-key";
    public static final String PROVIDER_CALLBACK_SECRET = "provider-test-callback-secret";

    private static final String KAFKA_LISTENER = "kafka:19092";
    private static final String SETTLE_ADDRESS = "settle:8080";
    private static final int CARDSIM_PORT = 8090;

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
                .withNetworkAliases("settle")
                .dependsOn(settlePostgresContainer, kafkaContainer)
                .withExposedPorts(8080)
                .withEnv("SPRING_DATASOURCE_URL", "jdbc:postgresql://settle-db:5432/settle")
                .withEnv("SPRING_DATASOURCE_USERNAME", "settle")
                .withEnv("SPRING_DATASOURCE_PASSWORD", "settle")
                .withEnv("SPRING_KAFKA_BOOTSTRAP_SERVERS", KAFKA_LISTENER)
                .withEnv("SETTLE_SECURITY_CLIENTS_TENDER_SECRET", TENDER_CLIENT_SECRET)
                .withEnv(
                        "SETTLE_SECURITY_CLIENTS_TENDER_SCOPES",
                        "accounts:read,accounts:write,transfers:write,accounts:system")
                .withEnv("SETTLE_SECURITY_CLIENTS_BANK_SECRET", BANK_CLIENT_SECRET)
                .withEnv("SETTLE_SECURITY_CLIENTS_BANK_SCOPES", "accounts:read,accounts:write,transfers:write,admin")
                // Expire holds within a second of their timeout, so expiry tests wait briefly.
                .withEnv("SETTLE_PENDING_TRANSFERS_EXPIRY_INTERVAL", "PT0.5S")
                .waitingFor(Wait.forHttp("/actuator/health/readiness")
                        .forStatusCode(200)
                        .withStartupTimeout(Duration.ofMinutes(2)));
    }

    @Bean
    ToxiproxyContainer settleProxyContainer(Network settleNetwork) {
        return new ToxiproxyContainer(DockerImageName.parse("ghcr.io/shopify/toxiproxy:2.13.0"))
                .withNetwork(settleNetwork);
    }

    /** Takes the settle container only so it has started before tender is pointed at it. */
    @Bean
    SettleOutage settleOutage(ToxiproxyContainer settleProxyContainer, GenericContainer<?> settleContainer)
            throws IOException {
        return SettleOutage.create(settleProxyContainer, SETTLE_ADDRESS);
    }

    @Bean
    CallbackInbox callbackInbox(JsonMapper json) throws IOException {
        return new CallbackInbox(json);
    }

    /** Where the simulator sends its callbacks, reached from its container through an exposed host port. */
    @FunctionalInterface
    interface CallbackTarget {
        String url();
    }

    /** The tests' inbox; a local run replaces it with tender itself (see {@link TestTenderApplication}). */
    @Bean
    CallbackTarget callbackTarget(CallbackInbox callbackInbox) {
        return callbackInbox::url;
    }

    /**
     * The simulator's jar, which the build passes in; run the tests through Gradle to get it. Takes the callback target
     * so the host port it listens on is exposed before the container starts.
     */
    @Bean
    GenericContainer<?> cardsimContainer(CallbackTarget callbackTarget) {
        String jar = System.getProperty("tender.simulator.jar");
        if (jar == null) {
            throw new IllegalStateException("tender.simulator.jar is unset: run the tests with ./gradlew test");
        }
        var image = new ImageFromDockerfile("tender-cardsim", false)
                .withFileFromPath("cardsim.jar", Path.of(jar))
                .withDockerfileFromBuilder(dockerfile -> dockerfile
                        .from("eclipse-temurin:25-jre")
                        .copy("cardsim.jar", "/app/cardsim.jar")
                        .entryPoint("java", "-jar", "/app/cardsim.jar")
                        .build());
        return new GenericContainer<>(image)
                .withExposedPorts(CARDSIM_PORT)
                .withEnv("CARDSIM_API_KEY", PROVIDER_API_KEY)
                .withEnv("CARDSIM_CALLBACK_SECRET", PROVIDER_CALLBACK_SECRET)
                .waitingFor(Wait.forHttp("/actuator/health").forStatusCode(200));
    }

    public static String cardsimBaseUrl(GenericContainer<?> cardsimContainer) {
        return "http://" + cardsimContainer.getHost() + ":" + cardsimContainer.getMappedPort(CARDSIM_PORT);
    }

    @Bean
    DynamicPropertyRegistrar providerProperties(GenericContainer<?> cardsimContainer, CallbackTarget callbackTarget) {
        return registry -> {
            registry.add("tender.provider.callback-url", callbackTarget::url);
            registry.add("tender.provider.base-url", () -> cardsimBaseUrl(cardsimContainer));
            registry.add("tender.provider.api-key", () -> PROVIDER_API_KEY);
            registry.add("tender.provider.callback-secret", () -> PROVIDER_CALLBACK_SECRET);
        };
    }

    static String settleBaseUrl(GenericContainer<?> settleContainer) {
        return "http://" + settleContainer.getHost() + ":" + settleContainer.getMappedPort(8080);
    }

    @Bean
    DynamicPropertyRegistrar settleProperties(SettleOutage settleOutage) {
        return registry -> {
            registry.add("tender.settle.base-url", settleOutage::baseUrl);
            registry.add("spring.security.oauth2.client.registration.settle.client-secret", () -> TENDER_CLIENT_SECRET);
            registry.add(
                    "spring.security.oauth2.client.registration.settle-system.client-secret",
                    () -> TENDER_CLIENT_SECRET);
        };
    }
}
