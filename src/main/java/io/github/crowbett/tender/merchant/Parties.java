package io.github.crowbett.tender.merchant;

import io.github.crowbett.tender.security.ApiKeys;
import io.github.crowbett.tender.settle.SettleAccount;
import io.github.crowbett.tender.settle.SettleLedger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Opens merchants and wallet customers and finds them. Opening one first opens its settle account, outside any
 * transaction since it is a network call, then records the mapping; if tender dies in between, settle keeps an empty
 * account that nothing refers to, which holds no money and harms nothing.
 */
@Component
public class Parties {

    /** A new merchant and its API key, whose secret is shown only this once. */
    public record NewMerchant(Party merchant, String apiKey) {}

    /** The id {@link #merchants} starts after to list from the first merchant: the nil UUID sorts first. */
    public static final UUID FIRST = new UUID(0, 0);

    private final JdbcClient jdbc;
    private final SettleLedger settle;
    private final ApiKeys keys;
    private final TransactionTemplate tx;
    private final Clock clock;

    Parties(JdbcClient jdbc, SettleLedger settle, ApiKeys keys, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.settle = settle;
        this.keys = keys;
        this.tx = tx;
        this.clock = clock;
    }

    NewMerchant openMerchant(String name, String currency) {
        UUID id = UUID.randomUUID();
        SettleAccount account = settle.openAccount("merchant:" + id, currency);
        return Objects.requireNonNull(tx.execute(status -> {
            Party merchant = insert("merchant", id, name, currency, account.id());
            return new NewMerchant(merchant, keys.issue(merchant.id()));
        }));
    }

    Party openCustomer(String name, String currency) {
        UUID id = UUID.randomUUID();
        SettleAccount account = settle.openAccount("customer:" + id, currency);
        return Objects.requireNonNull(tx.execute(status -> insert("customer", id, name, currency, account.id())));
    }

    public Party merchant(UUID id) {
        return find("merchant", id);
    }

    /** Up to {@code limit} merchants in id order after {@code after}: a page for jobs that visit them all. */
    public List<Party> merchants(UUID after, int limit) {
        return jdbc.sql("""
                        select id, name, currency, settle_account_id, created_at from merchant
                        where id > ? order by id limit ?
                        """).params(after, limit).query(Parties::party).list();
    }

    public Party customer(UUID id) {
        return find("customer", id);
    }

    /**
     * Tender's card clearing account in settle for {@code currency}, opened the first time it is needed. Two callers
     * racing to open it each open a settle account, but only one is recorded and used; the other stays empty.
     */
    public UUID clearingAccount(String currency) {
        return findClearingAccount(currency).orElseGet(() -> {
            SettleAccount account = settle.openSystemAccount("clearing:card:" + currency, currency);
            jdbc.sql("""
                            insert into clearing_account (currency, settle_account_id, created_at) values (?, ?, ?)
                            on conflict (currency) do nothing
                            """)
                    .params(currency, account.id(), clock.instant().atOffset(ZoneOffset.UTC))
                    .update();
            return findClearingAccount(currency).orElseThrow();
        });
    }

    /** The currencies tender has a card clearing account in: those it has taken card payments in. */
    public List<String> clearingCurrencies() {
        return jdbc.sql("select currency from clearing_account order by currency")
                .query((rs, row) -> rs.getString("currency"))
                .list();
    }

    /** Tender's card clearing account in settle for {@code currency}, if it has needed one yet. */
    public Optional<UUID> findClearingAccount(String currency) {
        return jdbc.sql("select settle_account_id from clearing_account where currency = ?")
                .param(currency)
                .query((rs, row) -> rs.getObject("settle_account_id", UUID.class))
                .optional();
    }

    /** What a wallet customer can spend: its settle balance less what payments hold. */
    long availableBalance(Party customer) {
        return settle.account(customer.settleAccountId()).availableBalance();
    }

    private Party insert(String table, UUID id, String name, String currency, UUID settleAccountId) {
        Instant now = clock.instant();
        jdbc.sql("insert into " + table + " (id, name, currency, settle_account_id, created_at) values (?, ?, ?, ?, ?)")
                .params(id, name, currency, settleAccountId, now.atOffset(ZoneOffset.UTC))
                .update();
        return new Party(id, name, currency, settleAccountId, now);
    }

    private Party find(String table, UUID id) {
        return jdbc.sql("select id, name, currency, settle_account_id, created_at from " + table + " where id = ?")
                .param(id)
                .query(Parties::party)
                .optional()
                .orElseThrow(() -> new PartyNotFoundException(table, id));
    }

    private static Party party(ResultSet rs, int row) throws SQLException {
        return new Party(
                rs.getObject("id", UUID.class),
                rs.getString("name"),
                rs.getString("currency"),
                rs.getObject("settle_account_id", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
