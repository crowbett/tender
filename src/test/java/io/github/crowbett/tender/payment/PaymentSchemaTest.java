package io.github.crowbett.tender.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.crowbett.tender.IntegrationTest;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Postgres guards the payment lifecycle by itself, so even a direct write cannot skip a step: these tests write SQL,
 * not API calls. The transition test checks the database and {@link PaymentStatus} agree on every pair of states.
 */
@IntegrationTest
class PaymentSchemaTest {

    private static final long AMOUNT = 1_000;
    private static final OffsetDateTime NOW = OffsetDateTime.now(ZoneOffset.UTC);

    @Autowired
    JdbcClient jdbc;

    @Test
    void theDatabaseAllowsExactlyTheTransitionsTheCodeAllows() {
        List<String> disagreements = new ArrayList<>();
        for (PaymentStatus from : PaymentStatus.values()) {
            for (PaymentStatus to : PaymentStatus.values()) {
                if (from == to) {
                    continue;
                }
                UUID payment = paymentIn(from);
                boolean accepted = tryMove(payment, to);
                if (accepted != from.canMoveTo(to)) {
                    disagreements.add(from + " -> " + to + (accepted ? " accepted" : " refused"));
                }
            }
        }
        assertThat(disagreements).isEmpty();
    }

    @Test
    void refundsCanNeverExceedTheCapturedAmount() {
        UUID payment = paymentIn(PaymentStatus.CAPTURED);
        jdbc.sql("update payment set refunded_amount = ? where id = ?")
                .params(AMOUNT, payment)
                .update();

        assertThatThrownBy(() -> jdbc.sql("update payment set refunded_amount = ? where id = ?")
                        .params(AMOUNT + 1, payment)
                        .update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("payment_refunds_within_capture");
    }

    @Test
    void aPaymentIsCapturedOnceAndRefundedOnlyAfterCapture() {
        UUID captured = paymentIn(PaymentStatus.CAPTURED);
        UUID authorized = paymentIn(PaymentStatus.AUTHORIZED);

        assertThatThrownBy(() -> jdbc.sql("update payment set captured_amount = 10 where id = ?")
                        .param(captured)
                        .update())
                .hasMessageContaining("captured once");
        assertThatThrownBy(() -> jdbc.sql("update payment set refunded_amount = 1 where id = ?")
                        .param(authorized)
                        .update())
                .hasMessageContaining("refunds only once captured");
    }

    @Test
    void whatAPaymentIsNeverChangesAndItIsNeverDeleted() {
        UUID payment = paymentIn(PaymentStatus.AUTHORIZED);

        assertThatThrownBy(() -> jdbc.sql("update payment set amount = amount + 1 where id = ?")
                        .param(payment)
                        .update())
                .hasMessageContaining("cannot change what it is");
        assertThatThrownBy(() -> jdbc.sql("update payment set settle_pending_id = ? where id = ?")
                        .params(UUID.randomUUID(), payment)
                        .update())
                .hasMessageContaining("cannot change what it is");
        assertThatThrownBy(() -> jdbc.sql("delete from payment where id = ?")
                        .param(payment)
                        .update())
                .hasMessageContaining("never deleted");
    }

    @Test
    void aPaymentIsPaidByExactlyOneOfAWalletAndACard() {
        UUID payment = paymentIn(PaymentStatus.AUTHORIZING);

        assertThatThrownBy(() -> jdbc.sql("update payment set card_token = 'tok_x' where id = ?")
                        .param(payment)
                        .update())
                .hasMessageContaining("cannot change what it is");
        assertThatThrownBy(() -> insertCardPayment(UUID.randomUUID(), UUID.randomUUID()))
                .hasMessageContaining("payment_paid_by_one");
    }

    @Test
    void aCardPaymentIsAuthorisedOnlyWithTheProvidersAuthorisationAndKeepsIt() {
        UUID payment = UUID.randomUUID();
        insertCardPayment(payment, null);

        assertThatThrownBy(() -> jdbc.sql("update payment set status = 'AUTHORIZED', expires_at = now() where id = ?")
                        .param(payment)
                        .update())
                .hasMessageContaining("payment_hold_known_once_authorized");
        jdbc.sql("""
                        update payment set status = 'AUTHORIZED', expires_at = now(), provider_authorization_id = ?
                        where id = ?
                        """).params("auth_" + payment, payment).update();
        assertThatThrownBy(() -> jdbc.sql("update payment set provider_authorization_id = 'auth_other' where id = ?")
                        .param(payment)
                        .update())
                .hasMessageContaining("cannot change what it is");
    }

    @Test
    void aPaymentStartsAuthorizing() {
        assertThatThrownBy(() -> insertPayment(UUID.randomUUID(), "AUTHORIZED"))
                .hasMessageContaining("must start AUTHORIZING");
    }

    @Test
    void aPaymentHasAtMostOneSettleCallInFlight() {
        UUID payment = paymentIn(PaymentStatus.AUTHORIZED);
        UUID merchant = merchantOf(payment);
        insertOperation(payment, merchant, "CAPTURE");

        assertThatThrownBy(() -> insertOperation(payment, merchant, "VOID"))
                .hasMessageContaining("payment_operation_one_in_flight");
    }

    private boolean tryMove(UUID payment, PaymentStatus to) {
        String assignments = switch (to) {
            case AUTHORIZED ->
                "status = 'AUTHORIZED', settle_pending_id = coalesce(settle_pending_id, gen_random_uuid()),"
                        + " expires_at = coalesce(expires_at, now())";
            case CAPTURED -> "status = 'CAPTURED', captured_amount = amount";
            default -> "status = '" + to + "', captured_amount = 0";
        };
        try {
            jdbc.sql("update payment set " + assignments + " where id = ?")
                    .param(payment)
                    .update();
            return true;
        } catch (DataAccessException e) {
            return false;
        }
    }

    /** A new payment walked along legal edges to {@code status}. */
    private UUID paymentIn(PaymentStatus status) {
        UUID payment = UUID.randomUUID();
        insertPayment(payment, "AUTHORIZING");
        switch (status) {
            case AUTHORIZING -> {}
            case DECLINED ->
                assertThat(tryMove(payment, PaymentStatus.DECLINED)).isTrue();
            case AUTHORIZED, CAPTURED, VOIDED, EXPIRED -> {
                assertThat(tryMove(payment, PaymentStatus.AUTHORIZED)).isTrue();
                if (status != PaymentStatus.AUTHORIZED) {
                    assertThat(tryMove(payment, status)).isTrue();
                }
            }
        }
        return payment;
    }

    private void insertPayment(UUID payment, String status) {
        UUID merchant = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        jdbc.sql(
                        "insert into merchant (id, name, currency, settle_account_id, created_at) values (?, 'm', 'USD', ?, ?)")
                .params(merchant, UUID.randomUUID(), NOW)
                .update();
        jdbc.sql(
                        "insert into customer (id, name, currency, settle_account_id, created_at) values (?, 'c', 'USD', ?, ?)")
                .params(customer, UUID.randomUUID(), NOW)
                .update();
        jdbc.sql("""
                        insert into payment (id, merchant_id, method, customer_id, amount, currency, status,
                            timeout_seconds, created_at, updated_at)
                        values (?, ?, 'WALLET', ?, ?, 'USD', ?, 60, ?, ?)
                        """)
                .params(payment, merchant, customer, AMOUNT, status, NOW, NOW)
                .update();
    }

    /** A card payment, which also names a wallet if {@code customer} is set. */
    private void insertCardPayment(UUID payment, @Nullable UUID customer) {
        UUID merchant = UUID.randomUUID();
        jdbc.sql(
                        "insert into merchant (id, name, currency, settle_account_id, created_at) values (?, 'm', 'USD', ?, ?)")
                .params(merchant, UUID.randomUUID(), NOW)
                .update();
        if (customer != null) {
            jdbc.sql(
                            "insert into customer (id, name, currency, settle_account_id, created_at) values (?, 'c', 'USD', ?, ?)")
                    .params(customer, UUID.randomUUID(), NOW)
                    .update();
        }
        jdbc.sql("""
                        insert into payment (id, merchant_id, method, customer_id, card_token, amount, currency, status,
                            timeout_seconds, created_at, updated_at)
                        values (:id, :merchant, 'CARD', :customer, 'tok_test', :amount, 'USD', 'AUTHORIZING', 60, :at, :at)
                        """)
                .param("id", payment)
                .param("merchant", merchant)
                .param("customer", customer, Types.OTHER)
                .param("amount", AMOUNT)
                .param("at", NOW)
                .update();
    }

    private UUID merchantOf(UUID payment) {
        return jdbc.sql("select merchant_id from payment where id = ?")
                .param(payment)
                .query(UUID.class)
                .single();
    }

    private void insertOperation(UUID payment, UUID merchant, String kind) {
        jdbc.sql("""
                        insert into payment_operation (id, payment_id, merchant_id, kind, amount, settle_key, state,
                            idempotency_key, request_hash, attempt_until, created_at)
                        values (?, ?, ?, ?, 1, ?, 'PENDING', ?, 'h', ?, ?)
                        """)
                .params(
                        UUID.randomUUID(),
                        payment,
                        merchant,
                        kind,
                        UUID.randomUUID().toString(),
                        UUID.randomUUID().toString(),
                        NOW,
                        NOW)
                .update();
    }
}
