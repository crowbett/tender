package io.github.crowbett.tender.settlement;

import static io.github.crowbett.tender.settlement.SettlementFixture.assertBalanced;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.crowbett.tender.Cardsim;
import io.github.crowbett.tender.Cardsim.SettlementFault;
import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.SettleOutage;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.payment.PaymentRecoveryRunner;
import io.github.crowbett.tender.settle.SettleLedger;
import io.github.crowbett.tender.settlement.SettlementAccounts.Purpose;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/**
 * Discrepancies closed: resolved when tender's records catch up with a file, or written off to the adjustments account
 * so clearing reconciles at zero. Each test pays in a currency of its own.
 */
@IntegrationTest
class SettlementDiscrepancyTest {

    @Autowired
    TenderApi api;

    @Autowired
    Cardsim cardsim;

    @Autowired
    WriteOffs writeOffs;

    @Autowired
    SettlementAccounts accounts;

    @Autowired
    SettleLedger settle;

    @Autowired
    Parties parties;

    @Autowired
    SettleOutage outage;

    @Autowired
    PaymentRecoveryRunner payments;

    @Autowired
    JdbcClient jdbc;

    SettlementFixture settlement;

    @BeforeEach
    void fixture() {
        settlement = new SettlementFixture(api, settle, parties, accounts, jdbc);
    }

    @AfterEach
    void endTheOutage() {
        outage.end();
    }

    /**
     * The card is captured, but settle never answers tender's credit to the merchant, so tender has not recorded the
     * capture when the provider's file lists it. Recovery records it later, and the next import matches the line.
     */
    @Test
    void aCaptureTenderRecordsAfterAFileListedItResolvesTheUnknownLine() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        Response authorized = api.authorizeCard(merchant, TenderApi.newKey(), Cardsim.newCard(), 1_000, currency);
        assertThat(authorized.status()).isEqualTo(201);
        parties.clearingAccount(currency);
        outage.begin();
        assertThat(api.capture(merchant, authorized.id(), null).status()).isEqualTo(503);
        outage.end();

        cardsim.settle(currency);
        assertThat(settlement.importOne(currency).path("matched").asInt()).isZero();
        assertThat(settlement
                        .discrepancy(currency, "UNKNOWN")
                        .path("difference")
                        .asLong())
                .isEqualTo(1_000);
        assertBalanced(settlement.reconcile(currency), 0, 0, 1_000);

        assertThat(payments.recover(authorized.id())).isEqualTo(1);
        assertBalanced(settlement.reconcile(currency), 1_000, 0, 1_000);

        assertThat(settlement.importNow(currency)).isEmpty();
        JsonNode resolved = settlement.discrepancy(currency, "UNKNOWN");
        assertThat(resolved.path("state").asString()).isEqualTo("RESOLVED");
        assertBalanced(settlement.reconcile(currency), 0, 0, 0);
        assertThat(settlement.clearingBalance(currency)).isZero();
    }

    @Test
    void everyKindWrittenOffLeavesClearingReconciledAtZero() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        String misstated = Cardsim.newCard();
        String repeated = Cardsim.newCard();
        String omitted = Cardsim.newCard();
        api.capturedByCard(merchant, misstated, 1_000, currency);
        api.capturedByCard(merchant, repeated, 2_000, currency);
        api.capturedByCard(merchant, omitted, 700, currency);
        cardsim.captureElsewhere(Cardsim.newCard(), 500, currency);
        cardsim.settlementFault(misstated, SettlementFault.MISSTATE);
        cardsim.settlementFault(repeated, SettlementFault.DUPLICATE);
        cardsim.settlementFault(omitted, SettlementFault.OMIT);
        settlement.graceRunsOut(currency);
        cardsim.settle(currency);
        settlement.importOne(currency);
        assertBalanced(settlement.reconcile(currency), 700, 0, 2_501);
        assertThat(settlement.clearingBalance(currency)).isEqualTo(2_501 - 700);

        List<UUID> transfers = new ArrayList<>();
        for (JsonNode discrepancy : settlement.discrepancies(currency)) {
            Response writeOff = settlement.writeOff(discrepancy);
            assertThat(writeOff.status()).isEqualTo(200);
            assertThat(writeOff.text("state")).isEqualTo("WRITTEN_OFF");
            transfers.add(UUID.fromString(writeOff.text("writeOffTransferId")));
        }

        assertThat(transfers).hasSize(4).doesNotHaveDuplicates();
        assertBalanced(settlement.reconcile(currency), 0, 0, 0);
        assertThat(settlement.clearingBalance(currency)).isZero();
        // Adjustments took the 2,501 the network overpaid and made good the 700 it never paid.
        assertThat(settlement.balance(Purpose.ADJUSTMENTS, currency)).isEqualTo(2_501 - 700);

        // Writing one off again changes nothing.
        JsonNode first = settlement.discrepancies(currency).getFirst();
        assertThat(settlement.writeOff(first).text("writeOffTransferId"))
                .isEqualTo(first.path("writeOffTransferId").asString());
        assertThat(settlement.balance(Purpose.ADJUSTMENTS, currency)).isEqualTo(2_501 - 700);

        // The omitted line turns up after its capture was written off: it repeats what is closed, not settles it.
        cardsim.settle(currency);
        assertThat(settlement.importOne(currency).path("matched").asInt()).isZero();
        assertThat(settlement.discrepancies(currency))
                .filteredOn(d -> d.path("state").asString().equals("OPEN"))
                .singleElement()
                .satisfies(d -> {
                    assertThat(d.path("kind").asString()).isEqualTo("DUPLICATE");
                    assertThat(d.path("difference").asLong()).isEqualTo(700);
                });
        assertBalanced(settlement.reconcile(currency), 0, 0, 700);
    }

    @Test
    void writeOffsSettleDoesNotAnswerAreFinishedOnceByRecovery() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        String omitted = Cardsim.newCard();
        api.capturedByCard(merchant, omitted, 700, currency);
        cardsim.captureElsewhere(Cardsim.newCard(), 500, currency);
        cardsim.settlementFault(omitted, SettlementFault.OMIT);
        settlement.graceRunsOut(currency);
        cardsim.settle(currency);
        settlement.importOne(currency);
        accounts.account(Purpose.ADJUSTMENTS, currency);

        outage.begin();
        List<Response> answers = settlement.discrepancies(currency).stream()
                .map(settlement::writeOff)
                .toList();
        outage.end();

        assertThat(answers).extracting(a -> a.text("state")).containsOnly("WRITING_OFF");
        ReconciliationView inFlight = settlement.reconcile(currency);
        assertThat(inFlight.writeOffsInFlight()).isEqualTo(2);
        assertThat(inFlight.difference()).isZero();
        assertThat(inFlight.unsettledCaptures()).isZero();

        assertThat(writeOffs.recover()).isZero();
        leasesRunOut(currency);
        assertThat(writeOffs.recover()).isEqualTo(2);
        assertThat(writeOffs.recover()).isZero();

        assertBalanced(settlement.reconcile(currency), 0, 0, 0);
        assertThat(settlement.clearingBalance(currency)).isZero();
        assertThat(settlement.balance(Purpose.ADJUSTMENTS, currency)).isEqualTo(500 - 700);
    }

    /** Tender stops after settle made the transfer but before it recorded it: recovery's repeat is replayed. */
    @Test
    void aWriteOffMadeButNotRecordedMovesMoneyOnce() {
        String currency = TenderApi.freshCurrency();
        api.openMerchant(currency);
        cardsim.captureElsewhere(Cardsim.newCard(), 500, currency);
        cardsim.settle(currency);
        settlement.importOne(currency);
        assertThat(settlement
                        .writeOff(settlement.discrepancy(currency, "UNKNOWN"))
                        .status())
                .isEqualTo(200);

        jdbc.sql("""
                        update settlement_discrepancy set state = 'WRITING_OFF', closed_at = null,
                            write_off_transfer_id = null, attempt_until = now()
                        where currency = ?
                        """).param(currency).update();
        assertThat(writeOffs.recover()).isEqualTo(1);

        assertBalanced(settlement.reconcile(currency), 0, 0, 0);
        assertThat(settlement.balance(Purpose.ADJUSTMENTS, currency)).isEqualTo(500);
    }

    /** Two recovery runs find the same stalled write-off: only the one holding its lease makes the transfer. */
    @Test
    void racingRecoveriesFinishAWriteOffOnce() throws Exception {
        String currency = TenderApi.freshCurrency();
        api.openMerchant(currency);
        cardsim.captureElsewhere(Cardsim.newCard(), 500, currency);
        cardsim.settle(currency);
        settlement.importOne(currency);
        accounts.account(Purpose.ADJUSTMENTS, currency);
        outage.begin();
        settlement.writeOff(settlement.discrepancy(currency, "UNKNOWN"));
        outage.end();
        leasesRunOut(currency);

        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService runs = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> done = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                done.add(runs.submit(() -> {
                    start.await();
                    return writeOffs.recover();
                }));
            }
            start.countDown();
            assertThat(done.get(0).get() + done.get(1).get()).isEqualTo(1);
        }
        assertBalanced(settlement.reconcile(currency), 0, 0, 0);
    }

    @Test
    void onlyAnOperatorWritesOff() {
        Merchant merchant = api.openMerchant();

        Response asMerchant = api.post(
                "/api/v1/settlement-discrepancies/" + UUID.randomUUID() + "/write-off", merchant.apiKey(), null, null);
        Response unknown = api.post(
                "/api/v1/settlement-discrepancies/" + UUID.randomUUID() + "/write-off",
                TenderApi.OPERATOR_KEY,
                null,
                null);

        assertThat(asMerchant.status()).isEqualTo(403);
        assertThat(unknown.status()).isEqualTo(404);
    }

    private void leasesRunOut(String currency) {
        jdbc.sql("update settlement_discrepancy set attempt_until = now() where currency = ? and state = 'WRITING_OFF'")
                .param(currency)
                .update();
    }
}
