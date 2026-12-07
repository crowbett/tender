package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.crowbett.tender.Cardsim;
import io.github.crowbett.tender.Cardsim.Operation;
import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.SettleOutage;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Customer;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.settle.SettleLedger;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Settle unreachable partway through an operation. Tender answers {@code 503 settle-unavailable} and keeps the
 * operation; once settle is back, recovery repeats it with the same keys, so money moves once.
 */
@IntegrationTest
class SettleOutageTest {

    @Autowired
    TenderApi api;

    @Autowired
    Cardsim cardsim;

    @Autowired
    SettleOutage outage;

    @Autowired
    SettleLedger settle;

    @Autowired
    PaymentRecovery recovery;

    @Autowired
    JdbcClient jdbc;

    @AfterEach
    void endTheOutage() {
        outage.end();
    }

    @Test
    void aWalletAuthorisationSettleNeverAnswersIsPlacedOnceByRecovery() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(1_000);

        outage.begin();
        Response response = api.authorize(merchant, customer, 400);
        outage.end();

        assertThat(response.status()).isEqualTo(503);
        assertThat(response.problem()).isEqualTo("settle-unavailable");
        UUID payment = UUID.fromString(response.text("paymentId"));
        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZING");

        leaseRunsOut(payment);
        recovery.recover();

        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZED");
        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(600);
    }

    /**
     * The card is charged but the merchant's credit from clearing gets no answer. The payment must not stay authorised
     * with the card's money stuck in clearing: recovery repeats the capture, which the provider answers from its key
     * without charging again, and then the credit.
     */
    @Test
    void aCardCaptureWhoseMerchantCreditGetsNoAnswerIsFinishedByRecoveryCreditingOnce() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        UUID payment = api.authorizedByCard(merchant, card, 1_000);

        outage.begin();
        Response capture = api.capture(merchant, payment, 600L);
        outage.end();

        assertThat(capture.status()).isEqualTo(503);
        assertThat(capture.problem()).isEqualTo("settle-unavailable");
        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZED");
        assertThat(settle.account(merchant.settleAccountId()).balance()).isZero();

        leaseRunsOut(payment);
        recovery.recover();

        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("CAPTURED");
        assertThat(api.payment(merchant, payment).number("capturedAmount")).isEqualTo(600);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(600);
        assertThat(cardsim.activity(card).requests(Operation.CAPTURE)).isEqualTo(2);
    }

    private void leaseRunsOut(UUID payment) {
        jdbc.sql("update payment_operation set attempt_until = now() where payment_id = ?")
                .param(payment)
                .update();
    }
}
