package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Customer;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.settle.SettleLedger;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Requests that race each other on one payment: whatever the interleaving, the money moves as one of them says. */
@IntegrationTest
class PaymentRacesTest {

    @Autowired
    TenderApi api;

    @Autowired
    SettleLedger settle;

    @Test
    void aRacingCaptureAndCancelResolveThePaymentOnce() throws Exception {
        for (int round = 0; round < 5; round++) {
            Merchant merchant = api.openMerchant();
            Customer customer = api.openCustomer(5_000);
            UUID payment = api.authorized(merchant, customer, 1_000);
            List<Callable<Response>> requests = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                requests.add(() -> api.capture(merchant, payment, null));
                requests.add(() -> api.cancel(merchant, payment));
            }

            List<Response> responses = race(requests);

            List<Response> won =
                    responses.stream().filter(r -> r.status() == 200).toList();
            assertThat(won).as("round %d: %s", round, responses).hasSize(1);
            assertThat(responses)
                    .filteredOn(r -> r.status() != 200)
                    .allSatisfy(r -> assertThat(r.status()).isEqualTo(409));
            String status = api.payment(merchant, payment).text("status");
            assertThat(status).isEqualTo(won.getFirst().text("status"));
            long merchantBalance = settle.account(merchant.settleAccountId()).balance();
            long walletBalance = settle.account(customer.settleAccountId()).balance();
            assertThat(settle.account(customer.settleAccountId()).availableBalance())
                    .isEqualTo(walletBalance);
            if (status.equals("CAPTURED")) {
                assertThat(merchantBalance).isEqualTo(1_000);
                assertThat(walletBalance).isEqualTo(4_000);
            } else {
                assertThat(status).isEqualTo("VOIDED");
                assertThat(merchantBalance).isZero();
                assertThat(walletBalance).isEqualTo(5_000);
            }
        }
    }

    @Test
    void racingRefundsNeverReturnMoreThanWasCaptured() throws Exception {
        Merchant merchant = api.openMerchant();
        Customer customer = api.openCustomer(5_000);
        UUID payment = api.authorized(merchant, customer, 1_000);
        api.capture(merchant, payment, null);
        List<Callable<Response>> requests = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            requests.add(() -> api.refund(merchant, payment, 300));
        }

        // Losers are refused as busy or over the cap; retry those that were only busy until each has an answer.
        long refunded = 0;
        List<Response> responses = race(requests);
        for (Response response : responses) {
            while (response.status() == 409 && response.problem().equals("payment-busy")) {
                response = api.refund(merchant, payment, 300);
            }
            if (response.status() == 201) {
                refunded += 300;
            } else {
                assertThat(response.problem()).isEqualTo("refund-exceeds-captured");
            }
        }

        assertThat(refunded).isEqualTo(900);
        assertThat(api.payment(merchant, payment).number("refundedAmount")).isEqualTo(900);
        assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(100);
        assertThat(settle.account(customer.settleAccountId()).balance()).isEqualTo(4_900);
    }

    /**
     * One request sent eight times at once, to a wallet holding exactly its amount. Settle answers a second call with
     * the same key while the first is still running with "insufficient funds" rather than a replay, so tender must never
     * make that second call: the duplicates are told the request is in progress, or replay its result.
     */
    @Test
    void theSameAuthorisationSentManyTimesAtOnceHoldsOnce() throws Exception {
        for (int round = 0; round < 5; round++) {
            Merchant merchant = api.openMerchant();
            Customer customer = api.openCustomer(1_000);
            String key = TenderApi.newKey();
            List<Callable<Response>> requests = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                requests.add(() -> api.authorize(merchant, key, customer, 1_000));
            }

            List<Response> responses = race(requests);

            assertThat(responses).filteredOn(r -> r.status() == 201).hasSize(1);
            UUID payment = responses.stream()
                    .filter(r -> r.status() == 201)
                    .findFirst()
                    .orElseThrow()
                    .id();
            assertThat(responses).allSatisfy(r -> {
                if (r.status() == 409) {
                    assertThat(r.problem()).isEqualTo("request-in-progress");
                } else {
                    assertThat(r.status()).isIn(200, 201);
                    assertThat(r.id()).isEqualTo(payment);
                    assertThat(r.text("status")).isEqualTo("AUTHORIZED");
                }
            });
            assertThat(api.payment(merchant, payment).text("status")).isEqualTo("AUTHORIZED");
            assertThat(settle.account(customer.settleAccountId()).availableBalance())
                    .isZero();
        }
    }

    /** The same capture sent eight times at once: the payment ends CAPTURED, never stuck AUTHORIZED, and pays once. */
    @Test
    void theSameCaptureSentManyTimesAtOnceCapturesOnce() throws Exception {
        for (int round = 0; round < 5; round++) {
            Merchant merchant = api.openMerchant();
            Customer customer = api.openCustomer(5_000);
            UUID payment = api.authorized(merchant, customer, 1_000);
            String key = TenderApi.newKey();
            List<Callable<Response>> requests = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                requests.add(() -> api.capture(merchant, key, payment, 1_000L));
            }

            List<Response> responses = race(requests);

            assertThat(responses).allSatisfy(r -> {
                if (r.status() == 409) {
                    assertThat(r.problem()).isEqualTo("request-in-progress");
                } else {
                    assertThat(r.status()).isEqualTo(200);
                    assertThat(r.text("status")).isEqualTo("CAPTURED");
                }
            });
            assertThat(api.payment(merchant, payment).text("status")).isEqualTo("CAPTURED");
            assertThat(settle.account(merchant.settleAccountId()).balance()).isEqualTo(1_000);
        }
    }

    /** Runs every call at once, as near as threads allow, and returns their results in order. */
    static <T> List<T> race(List<Callable<T>> calls) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(calls.size())) {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> call : calls) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }
}
