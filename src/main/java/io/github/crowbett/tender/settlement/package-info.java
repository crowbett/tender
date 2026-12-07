/**
 * Settlement and reconciliation of card money. Every card capture and refund tender records waits as an item until the
 * provider's settlement file lists it. Each file is imported once, by the provider's file id, its lines matched to the
 * items, and what it paid posted into the clearing account in settle: the net from the card network, the fees from
 * tender's provider-fees account. A line that does not match is kept as a discrepancy, and the reconciliation report
 * compares clearing's balance in settle with what tender's records say it should be.
 */
@NullMarked
package io.github.crowbett.tender.settlement;

import org.jspecify.annotations.NullMarked;
