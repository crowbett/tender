package io.github.crowbett.tender.settlement;

import io.github.crowbett.tender.settle.SettleAccount;
import io.github.crowbett.tender.settle.SettleLedger;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Tender's SYSTEM accounts in settle for settlement, per currency, opened the first time each is needed: the card
 * network, which pays files in (and so goes negative), the provider's fees, which tender bears, and adjustments, which
 * takes what operators write off. Two callers racing to
 * open one each open a settle account, but only one is recorded and used; the other stays empty.
 */
@Component
class SettlementAccounts {

    enum Purpose {
        NETWORK,
        FEES,
        ADJUSTMENTS
    }

    private final JdbcClient jdbc;
    private final SettleLedger settle;
    private final Clock clock;

    SettlementAccounts(JdbcClient jdbc, SettleLedger settle, Clock clock) {
        this.jdbc = jdbc;
        this.settle = settle;
        this.clock = clock;
    }

    UUID account(Purpose purpose, String currency) {
        return find(purpose, currency).orElseGet(() -> {
            SettleAccount account = settle.openSystemAccount(
                    "settlement:" + purpose.name().toLowerCase(Locale.ROOT) + ":" + currency, currency);
            jdbc.sql("""
                            insert into settlement_account (currency, purpose, settle_account_id, created_at)
                            values (?, ?, ?, ?)
                            on conflict (currency, purpose) do nothing
                            """)
                    .params(
                            currency,
                            purpose.name(),
                            account.id(),
                            clock.instant().atOffset(ZoneOffset.UTC))
                    .update();
            return find(purpose, currency).orElseThrow();
        });
    }

    private Optional<UUID> find(Purpose purpose, String currency) {
        return jdbc.sql("select settle_account_id from settlement_account where currency = ? and purpose = ?")
                .params(currency, purpose.name())
                .query((rs, row) -> rs.getObject("settle_account_id", UUID.class))
                .optional();
    }
}
