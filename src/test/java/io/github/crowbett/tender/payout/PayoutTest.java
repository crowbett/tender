package io.github.crowbett.tender.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import io.github.crowbett.tender.Cardsim;
import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.WebhookReceiver;
import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.merchant.Party;
import io.github.crowbett.tender.settle.SettleLedger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * Payouts checked against the money in settle. Each test opens merchants in a currency of its own, settled through the
 * card simulator's files, and pays them out for a day of its choosing.
 */
@IntegrationTest
class PayoutTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 12, 7);
    private static final LocalDate TUESDAY = MONDAY.plusDays(1);

    @Autowired
    TenderApi api;

    @Autowired
    Cardsim cardsim;

    @Autowired
    Payouts payouts;

    @Autowired
    PayoutStore store;

    @Autowired
    Parties parties;

    @Autowired
    SettleLedger settle;

    @Autowired
    WebhookReceiver receiver;

    @Autowired
    JdbcClient jdbc;

    @Test
    void aPayoutHoldsBackCardMoneyTheNetworkHasNotPaidAndPaysItOnceItHas() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        api.capturedByCard(merchant, Cardsim.newCard(), 1_000, currency);
        cardsim.settle(currency);
        api.capturedByCard(merchant, Cardsim.newCard(), 400, currency);
        importSettlementFiles(currency);

        assertThat(payouts.pay(party(merchant), MONDAY)).isTrue();

        assertThat(payouts(merchant)).singleElement().satisfies(p -> {
            assertThat(p.path("status").asString()).isEqualTo("PAID");
            assertThat(p.path("amount").asLong()).isEqualTo(1_000);
            assertThat(p.path("payoutDate").asString()).isEqualTo("2026-12-07");
        });
        assertThat(balance(merchant)).isEqualTo(400);
        assertThat(payoutAccountBalance(currency)).isEqualTo(1_000);

        // The rest is held back until a file settles it, then paid out the next day.
        assertThat(payouts.pay(party(merchant), MONDAY)).isFalse();
        cardsim.settle(currency);
        importSettlementFiles(currency);
        assertThat(payouts.pay(party(merchant), MONDAY)).isFalse();
        assertThat(payouts.pay(party(merchant), TUESDAY)).isTrue();

        assertThat(balance(merchant)).isZero();
        assertThat(payoutAccountBalance(currency)).isEqualTo(1_400);
        assertThat(payouts(merchant)).extracting(p -> p.path("amount").asLong()).containsExactly(400L, 1_000L);
    }

    /**
     * Tender stopped after settle credited the merchant for a capture but before it recorded the capture, so no file
     * can have settled it and no settlement item exists for it yet: the payout holds it back all the same.
     */
    @Test
    void aCaptureStillInFlightIsHeldBack() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        UUID payment = api.capturedByCard(merchant, Cardsim.newCard(), 1_000, currency);
        jdbc.sql("""
                        update payment_operation set state = 'PENDING', completed_at = null, settle_transfer_id = null,
                            provider_reference = null
                        where payment_id = ? and kind = 'CAPTURE'
                        """).param(payment).update();
        jdbc.sql("delete from settlement_item where payment_id = ?")
                .param(payment)
                .update();

        assertThat(payouts.pay(party(merchant), MONDAY)).isFalse();

        assertThat(balance(merchant)).isEqualTo(1_000);
        assertThat(payouts(merchant)).isEmpty();
    }

    /** Two instances run the day's payouts at once: the database lets only one payout per merchant per day through. */
    @Test
    void racingRunsPayAMerchantOutOnceADay() throws Exception {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = settledMerchant(currency, 1_000);
        Party party = party(merchant);

        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService runs = Executors.newFixedThreadPool(4)) {
            List<Future<Boolean>> paid = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                paid.add(runs.submit(() -> {
                    start.await();
                    return payouts.pay(party, MONDAY);
                }));
            }
            start.countDown();
            int count = 0;
            for (Future<Boolean> each : paid) {
                count += each.get() ? 1 : 0;
            }
            assertThat(count).isEqualTo(1);
        }
        assertThat(payouts(merchant)).hasSize(1);
        assertThat(balance(merchant)).isZero();
        assertThat(payoutAccountBalance(currency)).isEqualTo(1_000);
    }

    /** Tender recorded a payout and stopped before its settle call: recovery makes the call once the lease runs out. */
    @Test
    void aPayoutTenderStoppedBeforePayingIsPaidOnceByRecovery() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = settledMerchant(currency, 1_000);
        payoutAccountBalance(currency);
        recordedButNotPaid(merchant, currency, 1_000);

        assertThat(payouts.pay(party(merchant), MONDAY)).isFalse();
        assertThat(payouts.recover()).isZero();
        leasesRunOut(merchant);
        assertThat(payouts.recover()).isEqualTo(1);
        assertThat(payouts.recover()).isZero();

        assertThat(payouts(merchant))
                .singleElement()
                .satisfies(p -> assertThat(p.path("status").asString()).isEqualTo("PAID"));
        assertThat(balance(merchant)).isZero();
        assertThat(payoutAccountBalance(currency)).isEqualTo(1_000);
    }

    /** Two recovery runs find the same stalled payout: only the one holding its lease pays it. */
    @Test
    void racingRecoveriesPayAPayoutOnce() throws Exception {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = settledMerchant(currency, 1_000);
        payoutAccountBalance(currency);
        recordedButNotPaid(merchant, currency, 1_000);
        leasesRunOut(merchant);

        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService runs = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> paid = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                paid.add(runs.submit(() -> {
                    start.await();
                    return payouts.recover();
                }));
            }
            start.countDown();
            assertThat(paid.get(0).get() + paid.get(1).get()).isEqualTo(1);
        }
        assertThat(balance(merchant)).isZero();
        assertThat(payoutAccountBalance(currency)).isEqualTo(1_000);
    }

    /**
     * A payout is recorded for the whole balance, but before its transfer a refund spends part of the money, so settle
     * refuses the transfer. The payout fails, and the next run pays out what is left.
     */
    @Test
    void aPayoutARefundGotToFirstFailsAndTheNextRunPaysTheRest() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        UUID payment = api.capturedByCard(merchant, Cardsim.newCard(), 1_000, currency);
        cardsim.settle(currency);
        importSettlementFiles(currency);
        payoutAccountBalance(currency);
        recordedButNotPaid(merchant, currency, 1_000);

        assertThat(api.refund(merchant, payment, 300).status()).isEqualTo(201);
        leasesRunOut(merchant);
        assertThat(payouts.recover()).isZero();
        assertThat(payouts(merchant)).singleElement().satisfies(p -> {
            assertThat(p.path("status").asString()).isEqualTo("FAILED");
            assertThat(p.path("failure").asString()).isEqualTo("insufficient-funds");
        });

        assertThat(payouts.pay(party(merchant), MONDAY)).isTrue();

        assertThat(payouts(merchant))
                .extracting(
                        p -> p.path("status").asString(), p -> p.path("amount").asLong())
                .containsExactly(tuple("PAID", 700L), tuple("FAILED", 1_000L));
        assertThat(balance(merchant)).isZero();
        assertThat(payoutAccountBalance(currency)).isEqualTo(700);
    }

    /** Tender stops after settle made the transfer but before it recorded it: recovery's repeat is replayed. */
    @Test
    void aPayoutMadeButNotRecordedMovesMoneyOnce() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = settledMerchant(currency, 1_000);
        assertThat(payouts.pay(party(merchant), MONDAY)).isTrue();

        jdbc.sql("""
                        update payout set state = 'PENDING', settle_transfer_id = null, completed_at = null,
                            attempt_until = now()
                        where merchant_id = ?
                        """).param(merchant.id()).update();
        assertThat(payouts.recover()).isEqualTo(1);

        assertThat(balance(merchant)).isZero();
        assertThat(payoutAccountBalance(currency)).isEqualTo(1_000);
    }

    @Test
    void aPaidPayoutTellsTheMerchantByWebhook() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = settledMerchant(currency, 1_000);
        api.registerWebhook(merchant, receiver.newEndpoint());

        payouts.pay(party(merchant), MONDAY);

        UUID payout = UUID.fromString(payouts(merchant).getFirst().path("id").asString());
        List<String> payloads = jdbc.sql("select payload from webhook_event where merchant_id = ? and type = ?")
                .params(merchant.id(), "payout.paid")
                .query((rs, row) -> rs.getString("payload"))
                .list();
        assertThat(payloads).singleElement().satisfies(payload -> {
            assertThat(payload).contains("\"type\":\"payout.paid\"");
            assertThat(payload).contains("\"id\":\"" + payout + "\"");
            assertThat(payload).contains("\"amount\":1000");
            assertThat(payload).doesNotContain("\"payment\"");
        });
    }

    @Test
    void aMerchantSeesOnlyItsOwnPayouts() {
        String currency = TenderApi.freshCurrency();
        Merchant paid = settledMerchant(currency, 1_000);
        Merchant other = api.openMerchant(currency);
        payouts.pay(party(paid), MONDAY);

        assertThat(payouts(paid)).hasSize(1);
        assertThat(payouts(other)).isEmpty();
        assertThat(api.operator("/api/v1/payouts").status()).isEqualTo(403);
    }

    @Test
    void theDailyRunVisitsEveryMerchant() {
        String currency = TenderApi.freshCurrency();
        Merchant first = settledMerchant(currency, 1_000);
        Merchant second = settledMerchant(currency, 2_000);

        assertThat(payouts.payAll(TUESDAY)).isGreaterThanOrEqualTo(2);

        assertThat(balance(first)).isZero();
        assertThat(balance(second)).isZero();
        assertThat(payoutAccountBalance(currency)).isEqualTo(3_000);
    }

    /** A merchant with {@code amount} of card money the network has settled. */
    private Merchant settledMerchant(String currency, long amount) {
        Merchant merchant = api.openMerchant(currency);
        api.capturedByCard(merchant, Cardsim.newCard(), amount, currency);
        cardsim.settle(currency);
        importSettlementFiles(currency);
        return merchant;
    }

    private void importSettlementFiles(String currency) {
        Response imported =
                api.post("/api/v1/settlement-files/import?currency=" + currency, TenderApi.OPERATOR_KEY, null, null);
        assertThat(imported.status()).isEqualTo(200);
    }

    private List<JsonNode> payouts(Merchant merchant) {
        Response response = api.get(merchant, "/api/v1/payouts");
        assertThat(response.status()).isEqualTo(200);
        return response.body().valueStream().toList();
    }

    private Party party(Merchant merchant) {
        return parties.merchant(merchant.id());
    }

    private long balance(Merchant merchant) {
        return settle.account(merchant.settleAccountId()).balance();
    }

    /** The payouts account's balance in {@code currency}, opening the account if it is not open yet. */
    private long payoutAccountBalance(String currency) {
        UUID account = store.payoutAccount(currency).orElseGet(() -> {
            UUID opened =
                    settle.openSystemAccount("payouts:" + currency, currency).id();
            store.insertPayoutAccount(currency, opened, Instant.now());
            return store.payoutAccount(currency).orElseThrow();
        });
        return settle.account(account).balance();
    }

    /** A PENDING payout for MONDAY, recorded as {@link Payouts} records one before its settle call. */
    private void recordedButNotPaid(Merchant merchant, String currency, long amount) {
        Instant now = Instant.now();
        assertThat(store.insert(
                        UUID.randomUUID(), merchant.id(), currency, MONDAY, amount, now, now.plus(Duration.ofHours(1))))
                .isTrue();
    }

    private void leasesRunOut(Merchant merchant) {
        jdbc.sql("update payout set attempt_until = now() where merchant_id = ? and state = 'PENDING'")
                .param(merchant.id())
                .update();
    }
}
