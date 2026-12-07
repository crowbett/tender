package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Customer;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.settle.SettleAccount;
import io.github.crowbett.tender.settle.SettleLedger;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Each step of a wallet payment, checked against the money in settle as well as the state in tender. */
@IntegrationTest
class PaymentLifecycleTest {

    @Autowired
    TenderApi api;

    @Autowired
    SettleLedger settle;

    @Test
    void authorisingHoldsTheAmountInTheWalletWithoutMovingIt() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);

        Response response = api.authorize(merchant, customer, 1_200);

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.text("status")).isEqualTo("AUTHORIZED");
        assertThat(response.text("expiresAt")).isNotBlank();
        SettleAccount wallet = settle.account(customer.settleAccountId());
        assertThat(wallet.balance()).isEqualTo(5_000);
        assertThat(wallet.availableBalance()).isEqualTo(3_800);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isZero();
        assertThat(api.payment(merchant, response.id()).text("status")).isEqualTo("AUTHORIZED");
    }

    @Test
    void aWalletThatCannotCoverThePaymentIsDeclinedAndNothingIsHeld() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(500);

        Response response = api.authorize(merchant, customer, 1_200);

        assertThat(response.status()).isEqualTo(201);
        assertThat(response.text("status")).isEqualTo("DECLINED");
        assertThat(response.text("declineReason")).isEqualTo("insufficient-funds");
        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(500);
    }

    @Test
    void capturingMovesTheHeldMoneyToTheMerchant() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(merchant, customer, 1_200);

        Response response = api.capture(merchant, payment, null);

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.text("status")).isEqualTo("CAPTURED");
        assertThat(response.number("capturedAmount")).isEqualTo(1_200);
        assertThat(settle.account(customer.settleAccountId()).balance()).isEqualTo(3_800);
        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(3_800);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(1_200);
    }

    @Test
    void aPartialCaptureMovesPartAndReleasesTheRest() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(merchant, customer, 1_200);

        Response response = api.capture(merchant, payment, 700L);

        assertThat(response.text("status")).isEqualTo("CAPTURED");
        assertThat(response.number("capturedAmount")).isEqualTo(700);
        SettleAccount wallet = settle.account(customer.settleAccountId());
        assertThat(wallet.balance()).isEqualTo(4_300);
        assertThat(wallet.availableBalance()).isEqualTo(4_300);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(700);
    }

    @Test
    void aCaptureCannotExceedWhatWasAuthorised() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(merchant, customer, 1_200);

        Response response = api.capture(merchant, payment, 1_201L);

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.problem()).isEqualTo("amount-exceeds-authorized");
        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZED");
        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(3_800);
    }

    @Test
    void cancellingReleasesTheWholeHold() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(merchant, customer, 1_200);

        Response response = api.cancel(merchant, payment);

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.text("status")).isEqualTo("VOIDED");
        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(5_000);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isZero();
    }

    @Test
    void refundsMoveCapturedMoneyBackUpToWhatWasCaptured() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(merchant, customer, 1_200);
        api.capture(merchant, payment, 1_000L);

        Response first = api.refund(merchant, payment, 600);
        Response tooMuch = api.refund(merchant, payment, 401);
        Response rest = api.refund(merchant, payment, 400);
        Response more = api.refund(merchant, payment, 1);

        assertThat(first.status()).isEqualTo(201);
        assertThat(first.text("status")).isEqualTo("SUCCEEDED");
        assertThat(tooMuch.status()).isEqualTo(422);
        assertThat(tooMuch.problem()).isEqualTo("refund-exceeds-captured");
        assertThat(tooMuch.number("refundable")).isEqualTo(400);
        assertThat(rest.status()).isEqualTo(201);
        assertThat(more.status()).isEqualTo(422);
        assertThat(api.payment(merchant, payment).number("refundedAmount")).isEqualTo(1_000);
        assertThat(api.refunds(merchant, payment).body()).hasSize(2);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isZero();
        assertThat(settle.account(customer.settleAccountId()).balance()).isEqualTo(5_000);
    }

    @Test
    void onlyAnAuthorisedPaymentCanBeCapturedOrCancelled() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(10_000);
        UUID voided = api.authorized(merchant, customer, 100);
        api.cancel(merchant, voided);
        UUID captured = api.authorized(merchant, customer, 100);
        api.capture(merchant, captured, null);
        UUID declined = api.authorize(merchant, customer, 1_000_000).id();

        for (UUID payment : new UUID[] {voided, captured, declined}) {
            String status = api.payment(merchant, payment).text("status");
            Response capture = api.capture(merchant, payment, null);
            Response cancel = api.cancel(merchant, payment);
            assertThat(capture.status()).as("capture when %s", status).isEqualTo(409);
            assertThat(capture.problem()).isEqualTo("payment-not-authorized");
            assertThat(capture.number("status"))
                    .as("the problem keeps its HTTP status")
                    .isEqualTo(409);
            assertThat(capture.text("paymentStatus")).isEqualTo(status);
            assertThat(cancel.status()).as("cancel when %s", status).isEqualTo(409);
            assertThat(api.payment(merchant, payment).text("status")).isEqualTo(status);
        }
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(100);
    }

    @Test
    void onlyACapturedPaymentCanBeRefunded() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(10_000);
        UUID authorized = api.authorized(merchant, customer, 100);
        UUID voided = api.authorized(merchant, customer, 100);
        api.cancel(merchant, voided);

        for (UUID payment : new UUID[] {authorized, voided}) {
            Response refund = api.refund(merchant, payment, 50);
            assertThat(refund.status()).isEqualTo(409);
            assertThat(refund.problem()).isEqualTo("payment-not-captured");
        }
        assertThat(settle.account(merchant.settleAccountId()).balance()).isZero();
    }

    @Test
    void repeatingARequestWithItsKeyReturnsTheFirstResultAndHoldsOnce() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        String key = TenderApi.newKey();

        Response first = api.authorize(merchant, key, customer, 1_200);
        Response again = api.authorize(merchant, key, customer, 1_200);

        assertThat(again.status()).isEqualTo(200);
        assertThat(again.replayed()).isEqualTo("true");
        assertThat(again.id()).isEqualTo(first.id());
        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(3_800);

        String captureKey = TenderApi.newKey();
        api.capture(merchant, captureKey, first.id(), 500L);
        Response captureAgain = api.capture(merchant, captureKey, first.id(), 500L);
        assertThat(captureAgain.status()).isEqualTo(200);
        assertThat(captureAgain.replayed()).isEqualTo("true");
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(500);
    }

    @Test
    void aKeyCannotBeReusedForADifferentRequest() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        String key = TenderApi.newKey();
        api.authorize(merchant, key, customer, 1_200);

        Response response = api.authorize(merchant, key, customer, 1_300);

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.problem()).isEqualTo("idempotency-key-reused");
        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(3_800);
    }

    @Test
    void keysBelongToTheMerchantThatSentThem() {
        Merchant one = api.openMerchant();
        Merchant other = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        String key = TenderApi.newKey();

        Response first = api.authorize(one, key, customer, 1_000);
        Response second = api.authorize(other, key, customer, 1_000);

        assertThat(second.status()).isEqualTo(201);
        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(3_000);
    }

    @Test
    void aMerchantSeesOnlyItsOwnPayments() {
        Merchant owner = api.openMerchant();
        Merchant stranger = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(owner, customer, 1_000);

        assertThat(api.payment(stranger, payment).status()).isEqualTo(404);
        assertThat(api.capture(stranger, payment, null).status()).isEqualTo(404);
        assertThat(api.cancel(stranger, payment).status()).isEqualTo(404);
        assertThat(api.payment(owner, payment).text("status")).isEqualTo("AUTHORIZED");
    }

    @Test
    void aPaymentMustBeInTheCurrencyOfBothParties() {
        Merchant merchant = api.openMerchant("EUR");
        Customer customer = api.openCustomer(5_000);

        Response response = api.authorize(merchant, customer, 1_000);

        assertThat(response.status()).isEqualTo(422);
        assertThat(response.problem()).isEqualTo("currency-mismatch");
    }

    @Test
    void everyChangeNeedsAnIdempotencyKey() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);

        Response response = api.post(
                "/api/v1/payments",
                merchant.apiKey(),
                null,
                Map.of("customerId", customer.id(), "amount", 100, "currency", "USD"));

        assertThat(response.status()).isEqualTo(400);
        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(5_000);
    }
}
