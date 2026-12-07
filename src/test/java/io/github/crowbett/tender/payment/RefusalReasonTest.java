package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.crowbett.tender.payment.OperationRunner.CallOutcome;
import org.junit.jupiter.api.Test;

/**
 * A provider's reason for a refusal is stored in a column of {@link CardOperations#MAX_REASON} characters. One that did
 * not fit would fail every attempt to record the refusal, and the operation would be repeated forever.
 */
class RefusalReasonTest {

    @Test
    void aLongReasonIsCutToFitAndAShortOneIsKept() {
        String longReason = "x".repeat(CardOperations.MAX_REASON + 40);

        CallOutcome cut = CardOperations.bounded(new CallOutcome.Rejected(longReason, PaymentStatus.DECLINED));
        CallOutcome kept = CardOperations.bounded(new CallOutcome.Rejected("card_declined", PaymentStatus.DECLINED));

        assertThat(cut)
                .isEqualTo(new CallOutcome.Rejected("x".repeat(CardOperations.MAX_REASON), PaymentStatus.DECLINED));
        assertThat(kept).isEqualTo(new CallOutcome.Rejected("card_declined", PaymentStatus.DECLINED));
    }
}
