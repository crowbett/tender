package io.github.crowbett.tender.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/** Who may call what: merchants handle payments, operators open merchants and customers, nobody else gets in. */
@IntegrationTest
class ApiKeySecurityTest {

    @Autowired
    TenderApi api;

    @Test
    void aRequestWithoutAValidKeyIsUnauthenticated() {
        Merchant merchant = api.openMerchant();
        String forged = merchant.apiKey().substring(0, merchant.apiKey().length() - 1) + "x";

        for (String key : new String[] {null, "tk_nope_nope", forged, "not-a-key"}) {
            Response response = api.send(MockMvcRequestBuilders.get("/api/v1/payments/" + UUID.randomUUID()), key);
            assertThat(response.status()).as("key %s", key).isEqualTo(401);
            assertThat(response.problem()).isEqualTo("unauthenticated");
        }
    }

    @Test
    void merchantsCannotOpenMerchantsOrCustomers() {
        Merchant merchant = api.openMerchant();

        Response merchants =
                api.post("/api/v1/merchants", merchant.apiKey(), null, Map.of("name", "x", "currency", "USD"));
        Response customers =
                api.post("/api/v1/customers", merchant.apiKey(), null, Map.of("name", "x", "currency", "USD"));

        assertThat(merchants.status()).isEqualTo(403);
        assertThat(merchants.problem()).isEqualTo("access-denied");
        assertThat(customers.status()).isEqualTo(403);
    }

    @Test
    void operatorsCannotTakePayments() {
        Response response =
                api.send(MockMvcRequestBuilders.get("/api/v1/payments/" + UUID.randomUUID()), TenderApi.OPERATOR_KEY);

        assertThat(response.status()).isEqualTo(403);
    }

    @Test
    void healthIsOpenButOtherEndpointsAreNot() {
        assertThat(api.send(MockMvcRequestBuilders.get("/actuator/health"), null)
                        .status())
                .isEqualTo(200);
        assertThat(api.send(MockMvcRequestBuilders.get("/actuator/env"), TenderApi.OPERATOR_KEY)
                        .status())
                .isIn(401, 403, 404);
    }
}
