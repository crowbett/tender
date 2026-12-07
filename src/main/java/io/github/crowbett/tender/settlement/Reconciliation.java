package io.github.crowbett.tender.settlement;

import io.github.crowbett.tender.merchant.Parties;
import io.github.crowbett.tender.payment.CardMoneyMoved;
import io.github.crowbett.tender.settle.SettleLedger;
import io.github.crowbett.tender.settlement.SettlementStore.InFlight;
import io.github.crowbett.tender.settlement.SettlementStore.Unsettled;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Keeps the items settlement files are matched against, and compares clearing's balance in settle with tender's records.
 * An item is written in the transaction that records its capture or refund, so tender never has one without the other.
 */
@Component
class Reconciliation {

    private final SettlementStore store;
    private final SettleLedger settle;
    private final Parties parties;

    Reconciliation(SettlementStore store, SettleLedger settle, Parties parties) {
        this.store = store;
        this.settle = settle;
        this.parties = parties;
    }

    /** Runs in the publisher's transaction, which the store requires. */
    @EventListener
    void on(CardMoneyMoved moved) {
        store.insertItem(moved);
    }

    ReconciliationView report(String currency) {
        long balance = parties.findClearingAccount(currency)
                .map(id -> settle.account(id).balance())
                .orElse(0L);
        Unsettled unsettled = store.unsettled(currency);
        long open = store.openDifference(currency);
        int writingOff = store.writeOffsInFlight(currency);
        InFlight inFlight = store.inFlight(currency);
        long expected = Math.subtractExact(
                Math.addExact(Math.subtractExact(unsettled.refunded(), unsettled.captured()), open), inFlight.amount());
        return new ReconciliationView(
                currency,
                balance,
                expected,
                Math.subtractExact(balance, expected),
                unsettled.captured(),
                unsettled.refunded(),
                open,
                inFlight.files(),
                writingOff);
    }
}
