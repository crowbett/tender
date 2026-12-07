package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Customer;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.settle.SettleLedger;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Holds that outlive their timeout. Settle expires them and says so on its pending-transfer topic; tender learns either
 * from that event or from settle refusing a later capture, whichever comes first.
 */
@IntegrationTest
class HoldExpiryTest {

    @Autowired
    TenderApi api;

    @Autowired
    SettleLedger settle;

    @Autowired
    KafkaListenerEndpointRegistry listeners;

    @Autowired
    PaymentRecovery recovery;

    @Autowired
    PaymentStore store;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    Clock clock;

    @Test
    void settlesExpiryEventExpiresThePaymentAndTheWalletGetsItsMoneyBack() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = authorizeForOneSecond(merchant, customer, 1_000);

        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(api.payment(merchant, payment).text("status"))
                        .isEqualTo("EXPIRED"));

        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(5_000);
        Response capture = api.capture(merchant, payment, null);
        assertThat(capture.status()).isEqualTo(409);
        assertThat(capture.text("paymentStatus")).isEqualTo("EXPIRED");
    }

    @Test
    void aCaptureThatReachesAnExpiredHoldExpiresThePaymentWithoutMovingMoney() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        listeners.getListenerContainers().forEach(container -> container.stop());
        try {
            UUID payment = authorizeForOneSecond(merchant, customer, 1_000);
            await().atMost(Duration.ofSeconds(30))
                    .until(() -> settle.account(customer.settleAccountId()).availableBalance() == 5_000);
            assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZED");

            Response capture = api.capture(merchant, payment, null);

            assertThat(capture.status()).isEqualTo(409);
            assertThat(capture.problem()).isEqualTo("payment-not-authorized");
            assertThat(capture.text("paymentStatus")).isEqualTo("EXPIRED");
            assertThat(api.payment(merchant, payment).text("status")).isEqualTo("EXPIRED");
            assertThat(settle.account(merchant.settleAccountId()).balance()).isZero();
        } finally {
            listeners.getListenerContainers().forEach(container -> container.start());
        }
    }

    @Test
    void recoveryExpiresAPaymentWhoseExpiryEventNeverCame() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        listeners.getListenerContainers().forEach(container -> container.stop());
        try {
            UUID payment = authorizeForOneSecond(merchant, customer, 1_000);
            await().atMost(Duration.ofSeconds(30))
                    .until(() -> settle.account(customer.settleAccountId()).availableBalance() == 5_000);
            assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZED");

            recovery.expireOverdue(clock.instant());

            assertThat(api.payment(merchant, payment).text("status")).isEqualTo("EXPIRED");
            assertThat(settle.account(merchant.settleAccountId()).balance()).isZero();
        } finally {
            listeners.getListenerContainers().forEach(container -> container.start());
        }
    }

    @Test
    void recoveryLeavesAPaymentWithASettleCallInFlight() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = authorizeForOneSecond(merchant, customer, 1_000);
        String key = TenderApi.newKey();
        tx.executeWithoutResult(status -> store.insert(
                new Operation(
                        UUID.randomUUID(),
                        payment,
                        merchant.id(),
                        Operation.Kind.CAPTURE,
                        1_000,
                        Payments.settleKey(merchant.id(), key, Operation.Kind.CAPTURE),
                        Operation.State.PENDING,
                        key,
                        "h",
                        null,
                        null,
                        null,
                        clock.instant()),
                clock.instant().plusSeconds(60)));

        recovery.expireOverdue(clock.instant().plusSeconds(5));

        assertThat(store.find(payment).orElseThrow().status()).isNotEqualTo(PaymentStatus.EXPIRED);
    }

    private UUID authorizeForOneSecond(Merchant merchant, Customer customer, long amount) {
        Response response = api.post(
                "/api/v1/payments",
                merchant.apiKey(),
                TenderApi.newKey(),
                Map.of("customerId", customer.id(), "amount", amount, "currency", "USD", "timeoutSeconds", 1));
        assertThat(response.text("status")).isEqualTo("AUTHORIZED");
        return response.id();
    }
}
