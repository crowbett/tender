package io.github.crowbett.tender.provider;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A settlement file is imported only when its lines add up to the control totals the provider listed it with. */
class SettlementControlTotalsTest {

    private static final Instant AT = Instant.parse("2026-12-07T00:00:00Z");

    private static final ProviderSettlementLine CAPTURE = new ProviderSettlementLine(
            ProviderSettlementLine.Type.CAPTURE, "auth-1", null, "ref-1", 1_000, 59, "EUR", AT);
    private static final ProviderSettlementLine REFUND = new ProviderSettlementLine(
            ProviderSettlementLine.Type.REFUND, "auth-1", "refund-1", "ref-2", 300, 0, "EUR", AT);

    private static final ProviderSettlementFile FILE =
            new ProviderSettlementFile("sf_1", "EUR", AT, 2, 1_000, 300, 59, 641);

    @Test
    void aFileThatAddsUpPasses() {
        assertThat(CardProvider.mismatch(FILE, List.of(CAPTURE, REFUND))).isNull();
    }

    @Test
    void aFileCutShortIsRefused() {
        assertThat(CardProvider.mismatch(FILE, List.of(CAPTURE))).isEqualTo("1 lines, not 2");
    }

    @Test
    void linesThatDoNotAddUpToTheTotalsAreRefused() {
        ProviderSettlementLine more = new ProviderSettlementLine(
                ProviderSettlementLine.Type.CAPTURE, "auth-1", null, "ref-1", 1_001, 59, "EUR", AT);

        assertThat(CardProvider.mismatch(FILE, List.of(more, REFUND))).startsWith("captured 1001");
    }

    @Test
    void aNetThatIsNotCapturedLessRefundedLessFeesIsRefused() {
        ProviderSettlementFile wrongNet = new ProviderSettlementFile("sf_1", "EUR", AT, 2, 1_000, 300, 59, 700);

        assertThat(CardProvider.mismatch(wrongNet, List.of(CAPTURE, REFUND))).startsWith("net 700");
    }

    @Test
    void aLineInAnotherCurrencyOrARefundWithoutItsIdIsRefused() {
        ProviderSettlementLine dollars = new ProviderSettlementLine(
                ProviderSettlementLine.Type.CAPTURE, "auth-1", null, "ref-1", 1_000, 59, "USD", AT);
        ProviderSettlementLine anonymous = new ProviderSettlementLine(
                ProviderSettlementLine.Type.REFUND, "auth-1", null, "ref-2", 300, 0, "EUR", AT);

        assertThat(CardProvider.mismatch(FILE, List.of(dollars, REFUND))).isEqualTo("a line in USD");
        assertThat(CardProvider.mismatch(FILE, List.of(CAPTURE, anonymous))).startsWith("a malformed line");
    }
}
