package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/** A lease that could run out while its holder is still calling would let recovery make the same calls alongside it. */
class LeaseTest {

    @Test
    void anOperationCanTakeTwoProviderCallsAndThreeSettleCalls() {
        assertThat(OperationRunner.longestOperation(Duration.ofSeconds(20), Duration.ofSeconds(10)))
                .isEqualTo(Duration.ofSeconds(70));
    }

    @Test
    void tenderRefusesToStartWithALeaseNoLongerThanTheLongestOperation() {
        assertThatThrownBy(() -> OperationRunner.requireLeaseOutlasts(Duration.ofSeconds(30), Duration.ofSeconds(70)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("tender.settle.lease");
        assertThatThrownBy(() -> OperationRunner.requireLeaseOutlasts(Duration.ofSeconds(70), Duration.ofSeconds(70)))
                .isInstanceOf(IllegalStateException.class);
        assertThatCode(() -> OperationRunner.requireLeaseOutlasts(Duration.ofSeconds(71), Duration.ofSeconds(70)))
                .doesNotThrowAnyException();
    }
}
