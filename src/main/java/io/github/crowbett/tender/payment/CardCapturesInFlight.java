package io.github.crowbett.tender.payment;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Card captures tender has started but not recorded as done. Settle may already have credited the merchant for one
 * (tender stopped, or settle's answer was lost, between the credit and the record), and no settlement item exists for it
 * yet, so anything paying the merchant out must hold it back as well as the captures no file has settled.
 */
@Component
public class CardCapturesInFlight {

    private final JdbcClient jdbc;

    CardCapturesInFlight(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The total of the merchant's card captures still in flight, in minor units of the merchant's currency. */
    @Transactional(readOnly = true)
    public long amount(UUID merchantId) {
        return jdbc.sql("""
                        select coalesce(sum(o.amount), 0) from payment_operation o
                        join payment p on p.id = o.payment_id
                        where o.merchant_id = ? and o.kind = 'CAPTURE' and o.state = 'PENDING' and p.method = 'CARD'
                        """).param(merchantId).query(Long.class).single();
    }
}
