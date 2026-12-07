package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.crowbett.tender.Cardsim;
import io.github.crowbett.tender.Cardsim.Mode;
import io.github.crowbett.tender.Cardsim.Operation;
import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.settle.SettleLedger;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Card calls that fail, stall or act and then time out. Tender retries with the same key, asks the provider what
 * happened before deciding, and leaves the payment for recovery when nobody can say; a card is never charged, and a
 * merchant never credited, twice. The tests time out provider calls after a second (see {@link IntegrationTest}).
 */
@IntegrationTest
class CardResilienceTest {

    /** Longer than the read timeout, so every try of a faulty call times out. */
    private static final long PAST_THE_TIMEOUT = 1_500;

    @Autowired
    TenderApi api;

    @Autowired
    Cardsim cardsim;

    @Autowired
    SettleLedger settle;

    @Autowired
    PaymentRecovery recovery;

    @Autowired
    CircuitBreaker breaker;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    @AfterEach
    void closeTheBreaker() {
        breaker.reset();
    }

    @Test
    void anAuthorisationThatActsAndThenTimesOutEveryTimeIsFoundAndRecordedOnce() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        cardsim.fault(card, Operation.AUTHORIZE, Mode.TIMEOUT_AFTER_ACTING, PAST_THE_TIMEOUT, 3);

        Response response = api.authorizeCard(merchant, card, 1_000);

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.text("status")).isEqualTo("AUTHORIZED");
        Cardsim.Activity activity = cardsim.activity(card);
        assertThat(activity.requests(Operation.AUTHORIZE)).isEqualTo(3);
        assertThat(activity.authorizations()).isEqualTo(1);
    }

    @Test
    void aCaptureThatActsAndThenTimesOutCreditsTheMerchantOnce() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        UUID payment = api.authorizedByCard(merchant, card, 1_000);
        cardsim.fault(card, Operation.CAPTURE, Mode.TIMEOUT_AFTER_ACTING, PAST_THE_TIMEOUT, 3);

        Response capture = api.capture(merchant, payment, 600L);

        assertThat(capture.status()).isEqualTo(200);
        assertThat(capture.text("status")).isEqualTo("CAPTURED");
        assertThat(cardsim.activity(card).requests(Operation.CAPTURE)).isEqualTo(3);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(600);
    }

    @Test
    void aRefundThatActsAndThenTimesOutRefundsTheCardOnce() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        UUID payment = api.authorizedByCard(merchant, card, 1_000);
        api.capture(merchant, payment, null);
        cardsim.fault(card, Operation.REFUND, Mode.TIMEOUT_AFTER_ACTING, PAST_THE_TIMEOUT, 3);

        Response refund = api.refund(merchant, payment, 400);

        assertThat(refund.status()).isEqualTo(201);
        assertThat(refund.text("status")).isEqualTo("SUCCEEDED");
        assertThat(cardsim.activity(card).refunds()).isEqualTo(1);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(600);
    }

    @Test
    void aCallThatFailsIsRetriedWithItsKeyUntilItSucceeds() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        cardsim.fault(card, Operation.AUTHORIZE, Mode.FAIL, 0, 2);

        Response response = api.authorizeCard(merchant, card, 1_000);

        assertThat(response.text("status")).isEqualTo("AUTHORIZED");
        Cardsim.Activity activity = cardsim.activity(card);
        assertThat(activity.requests(Operation.AUTHORIZE)).isEqualTo(3);
        assertThat(activity.authorizations()).isEqualTo(1);
    }

    @Test
    void aProviderThatNeverAnswersLeavesThePaymentForRecoveryWhichAuthorisesItOnce() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        cardsim.fault(card, Operation.AUTHORIZE, Mode.FAIL, 0, 3);

        Response response = api.authorizeCard(merchant, card, 1_000);

        assertThat(response.status()).isEqualTo(503);
        assertThat(response.problem()).isEqualTo("provider-unavailable");
        UUID payment = UUID.fromString(response.text("paymentId"));
        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZING");

        // The lease on the unanswered call runs out, and recovery repeats it with the same key.
        jdbc.sql("update payment_operation set attempt_until = now() where payment_id = ?")
                .param(payment)
                .update();
        recovery.recover();

        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZED");
        Cardsim.Activity activity = cardsim.activity(card);
        assertThat(activity.requests(Operation.AUTHORIZE)).isEqualTo(4);
        assertThat(activity.authorizations()).isEqualTo(1);
    }

    @Test
    void enoughFailedCallsOpenTheBreakerWhichStopsCallingTheProvider() {
        Merchant merchant = api.openMerchant();
        for (int i = 0; i < 4; i++) {
            String failing = Cardsim.newCard();
            cardsim.fault(failing, Operation.AUTHORIZE, Mode.FAIL, 0, 3);
            assertThat(api.authorizeCard(merchant, failing, 100).status()).isEqualTo(503);
        }
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        String card = Cardsim.newCard();

        Response response = api.authorizeCard(merchant, card, 100);

        assertThat(response.status()).isEqualTo(503);
        assertThat(response.problem()).isEqualTo("provider-unavailable");
        assertThat(cardsim.activity(card).requests(Operation.AUTHORIZE)).isZero();
    }

    @Test
    void refusalsAreAnswersAndNeverOpenTheBreaker() {
        Merchant merchant = api.openMerchant();
        for (int i = 0; i < 12; i++) {
            String refusing = Cardsim.newCard();
            cardsim.fault(refusing, Operation.AUTHORIZE, Mode.REJECT, 0, 1);
            assertThat(api.authorizeCard(merchant, refusing, 100).text("status"))
                    .isEqualTo("DECLINED");
        }

        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }
}
