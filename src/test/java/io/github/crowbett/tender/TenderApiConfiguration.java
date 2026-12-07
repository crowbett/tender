package io.github.crowbett.tender;

import io.github.crowbett.tender.payment.PaymentRecoveryRunner;
import java.io.IOException;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@link TenderApi} helper for integration tests, sharing the bank's settle accounts across them, the {@link
 * Cardsim} control client, the {@link WebhookReceiver} merchant endpoints and the {@link PaymentRecoveryRunner}.
 */
@TestConfiguration(proxyBeanMethods = false)
class TenderApiConfiguration {

    @Bean
    TenderApi tenderApi(MockMvc mvc, JsonMapper json, GenericContainer<?> settleContainer) {
        return new TenderApi(mvc, json, TestcontainersConfiguration.settleBaseUrl(settleContainer));
    }

    @Bean
    WebhookReceiver webhookReceiver(JsonMapper json) throws IOException {
        return new WebhookReceiver(json);
    }

    @Bean
    Cardsim cardsim(GenericContainer<?> cardsimContainer) {
        return new Cardsim(TestcontainersConfiguration.cardsimBaseUrl(cardsimContainer));
    }

    @Bean
    PaymentRecoveryRunner paymentRecoveryRunner(ApplicationContext context, JdbcClient jdbc) {
        return new PaymentRecoveryRunner(context, jdbc);
    }
}
