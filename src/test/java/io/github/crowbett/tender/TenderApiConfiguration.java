package io.github.crowbett.tender;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@link TenderApi} helper for integration tests, sharing the bank's settle accounts across them, and the {@link
 * Cardsim} control client.
 */
@TestConfiguration(proxyBeanMethods = false)
class TenderApiConfiguration {

    @Bean
    TenderApi tenderApi(MockMvc mvc, JsonMapper json, GenericContainer<?> settleContainer) {
        return new TenderApi(mvc, json, TestcontainersConfiguration.settleBaseUrl(settleContainer));
    }

    @Bean
    Cardsim cardsim(GenericContainer<?> cardsimContainer) {
        return new Cardsim(TestcontainersConfiguration.cardsimBaseUrl(cardsimContainer));
    }
}
