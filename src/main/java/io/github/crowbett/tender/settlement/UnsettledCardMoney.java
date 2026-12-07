package io.github.crowbett.tender.settlement;

import io.github.crowbett.tender.payment.CardCapturesInFlight;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Card money credited to a merchant in settle that the card network has not paid tender yet: captures no settlement
 * file has settled (nor an operator written off), and captures still in flight. Paying it out would advance the
 * merchant money tender may never receive. Unsettled refunds are not netted against it: the merchant has paid those
 * already, and holding back more than needed is the safe side.
 */
@Component
public class UnsettledCardMoney {

    private final JdbcClient jdbc;
    private final CardCapturesInFlight inFlight;

    UnsettledCardMoney(JdbcClient jdbc, CardCapturesInFlight inFlight) {
        this.jdbc = jdbc;
        this.inFlight = inFlight;
    }

    /**
     * What to hold back of the merchant's balance, in minor units of the merchant's currency. Captures in flight are read
     * first: one that completes between the two reads is then counted twice, never missed.
     */
    public long of(UUID merchantId) {
        long flying = inFlight.amount(merchantId);
        long unsettled = jdbc.sql("""
                        select coalesce(sum(amount), 0) from settlement_item
                        where merchant_id = ? and type = 'CAPTURE' and settled_by is null and written_off_at is null
                        """).param(merchantId).query(Long.class).single();
        return Math.addExact(flying, unsettled);
    }
}
