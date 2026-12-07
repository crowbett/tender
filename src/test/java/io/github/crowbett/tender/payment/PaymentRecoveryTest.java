package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Customer;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.settle.SettleLedger;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A process that fails between settle's answer and tender's commit. The test does what a request does up to the
 * crash: it records the operation, then makes the settle call and throws the answer away. The recovery job, or the
 * merchant retrying with the same key, must finish the payment without moving the money a second time.
 */
@IntegrationTest
class PaymentRecoveryTest {

    @Autowired
    TenderApi api;

    @Autowired
    SettleLedger settle;

    @Autowired
    PaymentStore store;

    @Autowired
    OperationRunner runner;

    @Autowired
    PaymentRecovery recovery;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    Clock clock;

    @Test
    void aCaptureSettleAnsweredButTenderNeverRecordedIsFinishedByRecovery() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(merchant, customer, 1_000);

        crashAfterSettleAnswers(merchant, payment, Operation.Kind.CAPTURE, 600, TenderApi.newKey());

        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZED");
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(600);
        assertThat(api.capture(merchant, payment, null).problem()).isEqualTo("payment-busy");

        recovery.recover();

        Response recovered = api.payment(merchant, payment);
        assertThat(recovered.text("status")).isEqualTo("CAPTURED");
        assertThat(recovered.number("capturedAmount")).isEqualTo(600);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(600);
        assertThat(settle.account(customer.settleAccountId()).balance()).isEqualTo(4_400);
        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(4_400);
    }

    @Test
    void aRefundSettleAnsweredButTenderNeverRecordedMovesTheMoneyOnce() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(merchant, customer, 1_000);
        api.capture(merchant, payment, null);

        crashAfterSettleAnswers(merchant, payment, Operation.Kind.REFUND, 400, TenderApi.newKey());

        assertThat(settle.account(customer.settleAccountId()).balance()).isEqualTo(4_400);

        recovery.recover();
        recovery.recover();

        assertThat(api.payment(merchant, payment).number("refundedAmount")).isEqualTo(400);
        assertThat(api.refunds(merchant, payment).body().get(0).path("status").asString())
                .isEqualTo("SUCCEEDED");
        assertThat(settle.account(customer.settleAccountId()).balance()).isEqualTo(4_400);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(600);
    }

    @Test
    void theMerchantRetryingWithTheSameKeyFinishesThePaymentInsteadOfRecovery() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(merchant, customer, 1_000);
        String key = TenderApi.newKey();

        crashAfterSettleAnswers(merchant, payment, Operation.Kind.CAPTURE, 1_000, key);
        Response retry = api.capture(merchant, key, payment, 1_000L);

        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.replayed()).isEqualTo("true");
        assertThat(retry.text("status")).isEqualTo("CAPTURED");
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(1_000);
        assertThat(settle.account(customer.settleAccountId()).balance()).isEqualTo(4_000);
    }

    @Test
    void repeatingAnAuthorisationsSettleCallReplaysTheSameHold() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        String key = TenderApi.newKey();
        UUID payment = api.authorize(merchant, key, customer, 1_000).id();
        Operation authorize = store.findOperation(merchant.id(), key).orElseThrow();
        Payment stored = store.find(payment).orElseThrow();

        // Had the first answer been lost, recovery would make this call again with the operation's key.
        OperationRunner.SettleOutcome outcome = runner.call(authorize, stored);

        assertThat(outcome).isInstanceOf(OperationRunner.SettleOutcome.Succeeded.class);
        assertThat(((OperationRunner.SettleOutcome.Succeeded) outcome)
                        .transfer()
                        .id())
                .isEqualTo(stored.settlePendingId());
        assertThat(settle.account(customer.settleAccountId()).availableBalance())
                .isEqualTo(4_000);
    }

    @Test
    void whileTheFirstCallerHoldsTheLeaseNeitherARetryNorRecoveryCallsSettle() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(merchant, customer, 1_000);
        String key = TenderApi.newKey();

        crashAfterSettleAnswers(
                merchant,
                payment,
                Operation.Kind.CAPTURE,
                1_000,
                key,
                clock.instant().plusSeconds(60));
        Response retry = api.capture(merchant, key, payment, 1_000L);
        recovery.recover();

        assertThat(retry.status()).isEqualTo(409);
        assertThat(retry.problem()).isEqualTo("request-in-progress");
        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZED");
        assertThat(store.findOperation(merchant.id(), key).orElseThrow().isPending())
                .isTrue();
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(1_000);
    }

    /**
     * If a lease runs out while its call is still in settle, a second caller repeats the call with the same key, and
     * settle may tell it the hold was already posted. That is this operation's own capture, not a refusal: the payment
     * must end CAPTURED, whichever caller records first.
     */
    @Test
    void aCaptureRepeatedWhileItsFirstCallIsStillRunningIsNotRecordedAsRefused() throws Exception {
        for (int round = 0; round < 5; round++) {
            Merchant merchant = api.openMerchant();
            Customer customer = api.openCustomer(5_000);
            UUID payment = api.authorized(merchant, customer, 1_000);
            Operation operation =
                    record(merchant, payment, Operation.Kind.CAPTURE, 1_000, TenderApi.newKey(), clock.instant());
            List<Callable<OperationRunner.Result>> callers = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                callers.add(() -> runner.runLeased(operation));
            }

            PaymentRacesTest.race(callers);

            assertThat(api.payment(merchant, payment).text("status")).isEqualTo("CAPTURED");
            assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(1_000);
        }
    }

    @Test
    void aCaptureSettleRefusesLeavesThePaymentAuthorisedAndSaysWhy() {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(merchant, customer, 1_000);
        String key = TenderApi.newKey();
        // More than the hold: tender's own check would refuse this, so record it directly to reach settle's refusal.
        record(merchant, payment, Operation.Kind.CAPTURE, 1_001, key, clock.instant());

        Response response = api.capture(merchant, key, payment, 1_001L);

        assertThat(response.status()).isEqualTo(409);
        assertThat(response.problem()).isEqualTo("ledger-refused");
        assertThat(response.text("failure")).isEqualTo("amount-exceeds-pending");
        assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZED");
        assertThat(api.capture(merchant, payment, null).text("status")).isEqualTo("CAPTURED");
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(1_000);
    }

    /**
     * Records the operation the request would record, under the payment's lock, then makes the settle call and drops
     * settle's answer, as a process killed before its second transaction would.
     */
    private void crashAfterSettleAnswers(
            Merchant merchant, UUID paymentId, Operation.Kind kind, long amount, String key) {
        // The process that died held the lease; by the time anyone looks again it has run out.
        crashAfterSettleAnswers(merchant, paymentId, kind, amount, key, clock.instant());
    }

    private void crashAfterSettleAnswers(
            Merchant merchant, UUID paymentId, Operation.Kind kind, long amount, String key, Instant leaseUntil) {
        Operation operation = record(merchant, paymentId, kind, amount, key, leaseUntil);
        OperationRunner.SettleOutcome answer =
                runner.call(operation, store.find(paymentId).orElseThrow());
        assertThat(answer).isInstanceOf(OperationRunner.SettleOutcome.Succeeded.class);
    }

    /** Records an operation as a request would, under the payment's lock, without calling settle. */
    private Operation record(
            Merchant merchant, UUID paymentId, Operation.Kind kind, long amount, String key, Instant leaseUntil) {
        return tx.execute(status -> {
            assertThat(store.lock(paymentId)).isPresent();
            Operation recorded = new Operation(
                    UUID.randomUUID(),
                    paymentId,
                    merchant.id(),
                    kind,
                    amount,
                    Payments.settleKey(merchant.id(), key, kind),
                    Operation.State.PENDING,
                    key,
                    fingerprint(kind, paymentId, amount),
                    null,
                    null,
                    clock.instant());
            store.insert(recorded, leaseUntil);
            if (kind == Operation.Kind.REFUND) {
                store.refunded(paymentId, amount, clock.instant());
                store.insertRefund(recorded.id(), paymentId, amount, clock.instant());
            }
            return recorded;
        });
    }

    /** The request hash {@link Payments} stores for a capture or refund with an explicit amount. */
    private static String fingerprint(Operation.Kind kind, UUID paymentId, long amount) {
        return Payments.fingerprint(kind.name(), paymentId, amount);
    }
}
