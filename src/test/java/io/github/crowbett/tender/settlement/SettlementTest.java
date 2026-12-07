package io.github.crowbett.tender.settlement;

import static io.github.crowbett.tender.settlement.SettlementFixture.assertBalanced;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import io.github.crowbett.tender.Cardsim;
import io.github.crowbett.tender.Cardsim.SettlementFault;
import io.github.crowbett.tender.Cardsim.SettlementFile;
import io.github.crowbett.tender.IntegrationTest;
import io.github.crowbett.tender.SettleOutage;
import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Merchant;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.provider.ProviderSettlementFile;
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
 * Settlement files imported, matched and posted, checked against the money in settle. Each test pays in a currency of
 * its own, so clearing, the network and the fees accounts hold only that test's money.
 */
@IntegrationTest
class SettlementTest {

    @Autowired
    TenderApi api;

    @Autowired
    Cardsim cardsim;

    @Autowired
    SettlementImporter importer;

    @Autowired
    SettlementAccounts accounts;

    @Autowired
    SettleLedger settle;

    @Autowired
    Parties parties;

    @Autowired
    SettleOutage outage;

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

    @Test
    void aCleanFileSettlesEveryLineAndLeavesClearingHoldingOnlyWhatIsUnsettled() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        UUID first = api.capturedByCard(merchant, Cardsim.newCard(), 1_000, currency);
        api.capturedByCard(merchant, Cardsim.newCard(), 2_500, currency);
        assertThat(api.refund(merchant, first, 400).status()).isEqualTo(201);
        assertBalanced(settlement.reconcile(currency), 3_500, 400, 0);

        SettlementFile cut = cardsim.settle(currency);
        api.capturedByCard(merchant, Cardsim.newCard(), 700, currency);
        JsonNode file = settlement.importOne(currency);

        assertThat(file.path("id").asString()).isEqualTo(cut.id());
        assertThat(file.path("state").asString()).isEqualTo("POSTED");
        assertThat(file.path("lines").asInt()).isEqualTo(3);
        assertThat(file.path("matched").asInt()).isEqualTo(3);
        assertThat(file.path("fees").asLong()).isEqualTo(cut.fees()).isPositive();
        assertThat(cut.net()).isEqualTo(3_500 - 400 - cut.fees());
        assertBalanced(settlement.reconcile(currency), 700, 0, 0);
        assertThat(settlement.clearingBalance(currency)).isEqualTo(-700);
        assertThat(settlement.balance(Purpose.NETWORK, currency)).isEqualTo(-cut.net());
        assertThat(settlement.balance(Purpose.FEES, currency)).isEqualTo(-cut.fees());
        assertThat(settlement.discrepancies(currency)).isEmpty();
    }

    @Test
    void importingAFileAgainChangesNothing() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        api.capturedByCard(merchant, Cardsim.newCard(), 1_000, currency);
        SettlementFile cut = cardsim.settle(currency);
        assertThat(settlement.importNow(currency)).hasSize(1);

        assertThat(settlement.importNow(currency)).isEmpty();
        // The provider listing the same file again, as one that lost track of what was fetched might.
        assertThat(importer.importFile(asListed(cut))).isFalse();

        assertBalanced(settlement.reconcile(currency), 0, 0, 0);
        assertThat(settlement.clearingBalance(currency)).isZero();
        assertThat(settlement.balance(Purpose.NETWORK, currency)).isEqualTo(-cut.net());
        assertThat(api.operator("/api/v1/settlement-files?currency=" + currency).body())
                .hasSize(1);
    }

    @Test
    void linesThatDoNotMatchAreDiscrepanciesAndClearingStillReconciles() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        String misstatedCard = Cardsim.newCard();
        String repeatedCard = Cardsim.newCard();
        UUID misstated = api.capturedByCard(merchant, misstatedCard, 1_000, currency);
        UUID repeated = api.capturedByCard(merchant, repeatedCard, 2_000, currency);
        String elsewhere = cardsim.captureElsewhere(Cardsim.newCard(), 500, currency);
        cardsim.settlementFault(misstatedCard, SettlementFault.MISSTATE);
        cardsim.settlementFault(repeatedCard, SettlementFault.DUPLICATE);

        cardsim.settle(currency);
        JsonNode file = settlement.importOne(currency);

        assertThat(file.path("lines").asInt()).isEqualTo(4);
        assertThat(file.path("matched").asInt()).isEqualTo(1);
        assertThat(file.path("discrepancies").asInt()).isEqualTo(3);
        List<JsonNode> found = settlement.discrepancies(currency);
        assertThat(found)
                .extracting(
                        d -> d.path("kind").asString(),
                        d -> d.path("paymentId").asString(null),
                        d -> d.path("difference").asLong())
                .containsExactlyInAnyOrder(
                        tuple("MISSTATED", misstated.toString(), 1L),
                        tuple("DUPLICATE", repeated.toString(), 2_000L),
                        tuple("UNKNOWN", null, 500L));
        assertThat(found)
                .filteredOn(d -> d.path("kind").asString().equals("UNKNOWN"))
                .singleElement()
                .satisfies(
                        d -> assertThat(d.path("providerReference").asString()).isEqualTo(elsewhere));
        assertBalanced(settlement.reconcile(currency), 0, 0, 2_501);
        assertThat(settlement.clearingBalance(currency)).isEqualTo(2_501);
    }

    @Test
    void aCaptureNoFileListsByTheGracePeriodIsMissingUntilALateLineResolvesIt() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        String card = Cardsim.newCard();
        UUID payment = api.capturedByCard(merchant, card, 1_000, currency);
        cardsim.settlementFault(card, SettlementFault.OMIT);
        settlement.graceRunsOut(currency);

        cardsim.settle(currency);
        assertThat(settlement.importOne(currency).path("lines").asInt()).isZero();
        JsonNode missing = settlement.discrepancy(currency, "MISSING");
        assertThat(missing.path("state").asString()).isEqualTo("OPEN");
        assertThat(missing.path("paymentId").asString()).isEqualTo(payment.toString());
        assertThat(missing.path("amount").asLong()).isEqualTo(1_000);
        assertThat(missing.path("difference").asLong()).isZero();
        assertThat(missing.path("fileId").isNull()).isTrue();
        assertBalanced(settlement.reconcile(currency), 1_000, 0, 0);

        cardsim.settle(currency);
        assertThat(settlement.importOne(currency).path("matched").asInt()).isEqualTo(1);
        JsonNode resolved = settlement.discrepancy(currency, "MISSING");
        assertThat(resolved.path("state").asString()).isEqualTo("RESOLVED");
        assertThat(resolved.path("closedAt").isNull()).isFalse();
        assertBalanced(settlement.reconcile(currency), 0, 0, 0);
        assertThat(settlement.clearingBalance(currency)).isZero();

        // Settled now, it can no longer be written off.
        Response writeOff = settlement.writeOff(resolved);
        assertThat(writeOff.status()).isEqualTo(409);
        assertThat(writeOff.problem()).isEqualTo("discrepancy-closed");
    }

    @Test
    void aCaptureRecordedWithinTheGracePeriodIsNotMissing() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        String card = Cardsim.newCard();
        api.capturedByCard(merchant, card, 1_000, currency);
        cardsim.settlementFault(card, SettlementFault.OMIT);

        cardsim.settle(currency);
        settlement.importOne(currency);

        assertThat(settlement.discrepancies(currency)).isEmpty();
        assertBalanced(settlement.reconcile(currency), 1_000, 0, 0);
    }

    @Test
    void aFilePostedWhileSettleIsCutOffIsPostedOnceByRecovery() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        api.capturedByCard(merchant, Cardsim.newCard(), 1_000, currency);
        SettlementFile cut = cardsim.settle(currency);
        accounts.account(Purpose.NETWORK, currency);
        accounts.account(Purpose.FEES, currency);

        outage.begin();
        List<String> imported = importer.importNew(currency);
        outage.end();

        assertThat(imported).containsExactly(cut.id());
        ReconciliationView posting = settlement.reconcile(currency);
        assertThat(posting.filesPosting()).isEqualTo(1);
        assertThat(posting.difference()).isZero();
        assertThat(settlement.clearingBalance(currency)).isEqualTo(-1_000);

        assertThat(importer.recover()).isZero();
        leaseRunsOut(cut.id());
        assertThat(importer.recover()).isEqualTo(1);
        assertThat(importer.recover()).isZero();

        assertBalanced(settlement.reconcile(currency), 0, 0, 0);
        assertThat(settlement.balance(Purpose.NETWORK, currency)).isEqualTo(-cut.net());
        assertThat(settlement.balance(Purpose.FEES, currency)).isEqualTo(-cut.fees());
    }

    /** Two recovery runs (two tender instances, say) find the same stalled file: only the one holding its lease posts. */
    @Test
    void racingRecoveriesPostAFileOnce() throws Exception {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        api.capturedByCard(merchant, Cardsim.newCard(), 1_000, currency);
        SettlementFile cut = cardsim.settle(currency);
        accounts.account(Purpose.NETWORK, currency);
        accounts.account(Purpose.FEES, currency);
        outage.begin();
        importer.importNew(currency);
        outage.end();
        leaseRunsOut(cut.id());

        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService runs = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> posted = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                posted.add(runs.submit(() -> {
                    start.await();
                    return importer.recover();
                }));
            }
            start.countDown();
            assertThat(posted.get(0).get() + posted.get(1).get()).isEqualTo(1);
        }
        assertBalanced(settlement.reconcile(currency), 0, 0, 0);
        assertThat(settlement.balance(Purpose.NETWORK, currency)).isEqualTo(-cut.net());
    }

    /**
     * Tender stops after settle made a file's transfers but before it recorded them. Recovery makes the calls again
     * with the same keys, which settle answers by replaying, so the file is paid in once.
     */
    @Test
    void aFileWhosePostingsWereMadeButNotRecordedIsPaidInOnce() {
        String currency = TenderApi.freshCurrency();
        Merchant merchant = api.openMerchant(currency);
        api.capturedByCard(merchant, Cardsim.newCard(), 1_000, currency);
        SettlementFile cut = cardsim.settle(currency);
        assertThat(settlement.importNow(currency)).hasSize(1);

        jdbc.sql("""
                        update settlement_file set state = 'POSTING', posted_at = null, network_transfer_id = null,
                            fee_transfer_id = null, attempt_until = now()
                        where id = ?
                        """).param(cut.id()).update();
        assertThat(importer.recover()).isEqualTo(1);

        assertBalanced(settlement.reconcile(currency), 0, 0, 0);
        assertThat(settlement.clearingBalance(currency)).isZero();
        assertThat(settlement.balance(Purpose.NETWORK, currency)).isEqualTo(-cut.net());
        assertThat(settlement.balance(Purpose.FEES, currency)).isEqualTo(-cut.fees());
    }

    @Test
    void onlyAnOperatorSeesSettlement() {
        Merchant merchant = api.openMerchant();

        Response asMerchant = api.get(merchant, "/api/v1/reconciliation/USD");

        assertThat(asMerchant.status()).isEqualTo(403);
    }

    private static ProviderSettlementFile asListed(SettlementFile file) {
        return new ProviderSettlementFile(
                file.id(),
                file.currency(),
                file.cutoffAt(),
                file.lines(),
                file.captured(),
                file.refunded(),
                file.fees(),
                file.net());
    }

    private void leaseRunsOut(String fileId) {
        jdbc.sql("update settlement_file set attempt_until = now() where id = ?")
                .param(fileId)
                .update();
    }
}
