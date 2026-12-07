package io.github.crowbett.tender.payment;

import java.util.UUID;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Runs payment recovery, as its schedule would, for tests outside the payment module. */
public final class PaymentRecoveryRunner {

    private final ApplicationContext context;
    private final JdbcClient jdbc;

    public PaymentRecoveryRunner(ApplicationContext context, JdbcClient jdbc) {
        this.context = context;
        this.jdbc = jdbc;
    }

    /** Lets the leases on the payment's operations run out, then runs recovery once. */
    public int recover(UUID payment) {
        jdbc.sql("update payment_operation set attempt_until = now() where payment_id = ?")
                .param(payment)
                .update();
        return context.getBean(PaymentRecovery.class).recover();
    }
}
