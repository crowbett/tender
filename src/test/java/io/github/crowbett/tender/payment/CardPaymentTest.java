package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.crowbett.tender.Cardsim;
import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Customer;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.settle.SettleLedger;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Each step of a card payment, checked against what the provider was asked to do and the money in settle: captured
 * card money reaches the merchant from tender's clearing account, and refunds go back the same way.
 */
@IntegrationTest
class CardPaymentTest {

    @Autowired
    TenderApi api;

    @Autowired
    Cardsim cardsim;

    @Autowired
    SettleLedger settle;

    @Autowired
    Parties parties;

    @Autowired
    PaymentStore store;

    @Autowired
    OperationRunner runner;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    Clock clock;

    @Test
    void authorisingACardHoldsItAtTheProviderAndMovesNoMoneyInSettle() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();

        Response response = api.authorizeCard(merchant, card, 1_200);

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.text("status")).isEqualTo("AUTHORIZED");
        assertThat(response.text("method")).isEqualTo("CARD");
        assertThat(response.body().path("customerId").isNull()).isTrue();
        assertThat(response.text("expiresAt")).isNotBlank();
        assertThat(cardsim.activity(card).authorizations()).isEqualTo(1);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isZero();
    }

    @Test
    void aCardTheIssuerDeclinesIsDeclinedWithItsReason() {
        Merchant merchant = api.openMerchant();

        Response response = api.authorizeCard(merchant, Cardsim.decliningCard(), 1_200);

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.text("status")).isEqualTo("DECLINED");
        assertThat(response.text("declineReason")).isEqualTo("card_declined");
    }

    @Test
    void capturingPartOfACardPaymentCreditsTheMerchantFromClearing() {
        Merchant merchant = api.openMerchant();
        UUID payment = api.authorizedByCard(merchant, Cardsim.newCard(), 1_000);
        long clearingBefore = clearingBalance();

        Response capture = api.capture(merchant, payment, 700L);

        assertThat(capture.status()).isEqualTo(200);
        assertThat(capture.text("status")).isEqualTo("CAPTURED");
        assertThat(capture.number("capturedAmount")).isEqualTo(700);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(700);
        assertThat(clearingBalance()).isEqualTo(clearingBefore - 700);
    }

    @Test
    void cancellingVoidsTheAuthorisationAndMovesNoMoney() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        UUID payment = api.authorizedByCard(merchant, card, 1_000);

        Response cancel = api.cancel(merchant, payment);

        assertThat(cancel.status()).isEqualTo(200);
        assertThat(cancel.text("status")).isEqualTo("VOIDED");
        assertThat(cardsim.activity(card).requests(Cardsim.Operation.VOID)).isEqualTo(1);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isZero();
    }

    @Test
    void refundingTakesTheMoneyBackFromTheMerchantAndRefundsTheCard() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        UUID payment = api.authorizedByCard(merchant, card, 1_000);
        api.capture(merchant, payment, null);
        long clearingBefore = clearingBalance();

        Response refund = api.refund(merchant, payment, 400);

        assertThat(refund.status()).isEqualTo(201);
        assertThat(api.payment(merchant, payment).number("refundedAmount")).isEqualTo(400);
        assertThat(cardsim.activity(card).refunds()).isEqualTo(1);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(600);
        assertThat(clearingBalance()).isEqualTo(clearingBefore + 400);
    }

    @Test
    void aRefundTheProviderRefusesGivesTheMerchantItsMoneyBack() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        UUID payment = api.authorizedByCard(merchant, card, 1_000);
        api.capture(merchant, payment, null);
        long clearingBefore = clearingBalance();
        cardsim.fault(card, Cardsim.Operation.REFUND, Cardsim.Mode.REJECT, 0, 1);

        Response refund = api.refund(merchant, payment, 400);

        assertThat(refund.status()).isEqualTo(201);
        assertThat(refund.text("status")).isEqualTo("FAILED");
        assertThat(api.payment(merchant, payment).number("refundedAmount")).isZero();
        assertThat(cardsim.activity(card).refunds()).isZero();
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(1_000);
        assertThat(clearingBalance()).isEqualTo(clearingBefore);
    }

    /**
     * The provider refuses a refund, tender gives the merchant its money back, then dies before recording the refusal.
     * Recovery repeats the calls with the same key: the provider must repeat its refusal, not refund the card now.
     */
    @Test
    void aRefusedRefundRepeatedAfterACrashIsStillRefusedAndNeverRefundsTheCard() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        UUID payment = api.authorizedByCard(merchant, card, 1_000);
        api.capture(merchant, payment, null);
        long clearingBefore = clearingBalance();
        cardsim.fault(card, Cardsim.Operation.REFUND, Cardsim.Mode.REJECT, 0, 1);
        Operation refund = recordRefund(merchant, payment, 400);

        assertThat(runner.call(refund, store.find(payment).orElseThrow()))
                .isInstanceOf(OperationRunner.CallOutcome.Rejected.class);
        assertThat(runner.run(refund).answer()).isEqualTo(OperationRunner.Answer.RECORDED);

        assertThat(api.refunds(merchant, payment).body().get(0).path("status").asString())
                .isEqualTo("FAILED");
        assertThat(api.payment(merchant, payment).number("refundedAmount")).isZero();
        assertThat(cardsim.activity(card).refunds()).isZero();
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(1_000);
        assertThat(clearingBalance()).isEqualTo(clearingBefore);
    }

    @Test
    void aCaptureAfterTheIssuerExpiredTheAuthorisationExpiresThePaymentWithoutMovingMoney() {
        Merchant merchant = api.openMerchant();
        UUID payment = api.authorizedByCard(merchant, Cardsim.newCard(), 1_000);
        cardsim.expire(store.find(payment).orElseThrow().authorization());

        Response capture = api.capture(merchant, payment, null);

        assertThat(capture.status()).isEqualTo(409);
        assertThat(capture.text("paymentStatus")).isEqualTo("EXPIRED");
        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("EXPIRED");
        assertThat(settle.account(merchant.settleAccountId()).balance()).isZero();
    }

    @Test
    void repeatedCardRequestsReplayWithoutAskingTheProviderAgain() {
        Merchant merchant = api.openMerchant();
        String card = Cardsim.newCard();
        String authorizeKey = TenderApi.newKey();
        String captureKey = TenderApi.newKey();

        Response first = api.authorizeCard(merchant, authorizeKey, card, 1_000);
        Response again = api.authorizeCard(merchant, authorizeKey, card, 1_000);
        api.capture(merchant, captureKey, first.id(), null);
        Response captureAgain = api.capture(merchant, captureKey, first.id(), null);

        assertThat(again.id()).isEqualTo(first.id());
        assertThat(again.replayed()).isEqualTo("true");
        assertThat(captureAgain.replayed()).isEqualTo("true");
        Cardsim.Activity activity = cardsim.activity(card);
        assertThat(activity.requests(Cardsim.Operation.AUTHORIZE)).isEqualTo(1);
        assertThat(activity.requests(Cardsim.Operation.CAPTURE)).isEqualTo(1);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(1_000);
    }

    @Test
    void aPaymentNamesExactlyOneOfAWalletAndACard() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);

        Response both = api.post(
                "/api/v1/payments",
                merchant.apiKey(),
                TenderApi.newKey(),
                Map.of("customerId", customer.id(), "card", Cardsim.newCard(), "amount", 100, "currency", "USD"));
        Response neither = api.post(
                "/api/v1/payments", merchant.apiKey(), TenderApi.newKey(), Map.of("amount", 100, "currency", "USD"));

        assertThat(both.status()).isEqualTo(400);
        assertThat(neither.status()).isEqualTo(400);
    }

    @Test
    void aCardPaymentInAnotherCurrencyThanTheMerchantsIsRefused() {
        Merchant merchant = api.openMerchant("EUR");
        String card = Cardsim.newCard();

        Response response = api.authorizeCard(merchant, card, 1_000);

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.problem()).isEqualTo("currency-mismatch");
        assertThat(cardsim.activity(card).requests(Cardsim.Operation.AUTHORIZE)).isZero();
    }

    /** Records a refund as a request would, under the payment's lock, with a lease that has already run out. */
    private Operation recordRefund(Merchant merchant, UUID payment, long amount) {
        String key = TenderApi.newKey();
        Operation refund = new Operation(
                UUID.randomUUID(),
                payment,
                merchant.id(),
                Operation.Kind.REFUND,
                amount,
                Payments.settleKey(merchant.id(), key, Operation.Kind.REFUND),
                Operation.State.PENDING,
                key,
                "h",
                null,
                null,
                null,
                clock.instant());
        tx.executeWithoutResult(status -> {
            assertThat(store.lock(payment)).isPresent();
            store.insert(refund, clock.instant());
            store.refunded(payment, amount, clock.instant());
            store.insertRefund(refund.id(), payment, amount, clock.instant());
        });
        return refund;
    }

    private long clearingBalance() {
        return settle.account(parties.clearingAccount("USD")).balance();
    }
}
