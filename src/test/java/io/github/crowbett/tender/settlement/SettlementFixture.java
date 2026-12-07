package io.github.crowbett.tender.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.crowbett.tender.TenderApi;
import io.github.crowbett.tender.TenderApi.Response;
import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.settle.SettleLedger;
import io.github.crowbett.tender.settlement.SettlementAccounts.Purpose;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

/** The operator's settlement calls, and the balances in settle they are checked against, for the settlement tests. */
final class SettlementFixture {

    private final TenderApi api;
    private final SettleLedger settle;
    private final Parties parties;
    private final SettlementAccounts accounts;
    private final JdbcClient jdbc;

    SettlementFixture(
            TenderApi api, SettleLedger settle, Parties parties, SettlementAccounts accounts, JdbcClient jdbc) {
        this.api = api;
        this.settle = settle;
        this.parties = parties;
        this.accounts = accounts;
        this.jdbc = jdbc;
    }

    List<JsonNode> importNow(String currency) {
        Response response =
                api.post("/api/v1/settlement-files/import?currency=" + currency, TenderApi.OPERATOR_KEY, null, null);
        assertThat(response.status()).isEqualTo(200);
        return response.body().path("files").valueStream().toList();
    }

    /** Imports now, expecting exactly one new file, and returns it. */
    JsonNode importOne(String currency) {
        List<JsonNode> files = importNow(currency);
        assertThat(files).hasSize(1);
        return files.getFirst();
    }

    List<JsonNode> discrepancies(String currency) {
        return api.operator("/api/v1/settlement-discrepancies?currency=" + currency)
                .body()
                .valueStream()
                .toList();
    }

    /** The only discrepancy of {@code kind} in {@code currency}. */
    JsonNode discrepancy(String currency, String kind) {
        List<JsonNode> found = discrepancies(currency).stream()
                .filter(d -> d.path("kind").asString().equals(kind))
                .toList();
        assertThat(found).as("%s discrepancies", kind).hasSize(1);
        return found.getFirst();
    }

    Response writeOff(JsonNode discrepancy) {
        return api.post(
                "/api/v1/settlement-discrepancies/" + discrepancy.path("id").asString() + "/write-off",
                TenderApi.OPERATOR_KEY,
                null,
                null);
    }

    ReconciliationView reconcile(String currency) {
        JsonNode report = api.operator("/api/v1/reconciliation/" + currency).body();
        return new ReconciliationView(
                report.path("currency").asString(),
                report.path("clearingBalance").asLong(),
                report.path("expectedBalance").asLong(),
                report.path("difference").asLong(),
                report.path("unsettledCaptures").asLong(),
                report.path("unsettledRefunds").asLong(),
                report.path("openDiscrepancies").asLong(),
                report.path("filesPosting").asInt(),
                report.path("writeOffsInFlight").asInt());
    }

    /** Clearing holds exactly what tender's records say, with nothing in flight. */
    static void assertBalanced(
            ReconciliationView report, long unsettledCaptures, long unsettledRefunds, long openDiscrepancies) {
        assertThat(report.difference())
                .as("clearing's difference from tender's records")
                .isZero();
        assertThat(report.filesPosting()).isZero();
        assertThat(report.writeOffsInFlight()).isZero();
        assertThat(report.unsettledCaptures()).isEqualTo(unsettledCaptures);
        assertThat(report.unsettledRefunds()).isEqualTo(unsettledRefunds);
        assertThat(report.openDiscrepancies()).isEqualTo(openDiscrepancies);
    }

    long clearingBalance(String currency) {
        return settle.account(parties.clearingAccount(currency)).balance();
    }

    long balance(Purpose purpose, String currency) {
        return settle.account(accounts.account(purpose, currency)).balance();
    }

    /** The grace period passes for every capture and refund recorded in {@code currency} so far. */
    void graceRunsOut(String currency) {
        jdbc.sql("update settlement_item set recorded_at = recorded_at - interval '4 days' where currency = ?")
                .param(currency)
                .update();
    }
}
