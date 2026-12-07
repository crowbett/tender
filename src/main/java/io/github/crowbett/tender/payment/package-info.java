/**
 * Wallet payments as a saga over settle's holds. Authorising places a hold from the customer's wallet to the merchant;
 * capturing posts it, in full or in part; cancelling voids it; refunds move captured money back. Every settle call is
 * recorded as an operation before it is made, with an idempotency key derived from the merchant's, so a retry, a crash
 * or the recovery job repeats the call instead of making a second one.
 */
@NullMarked
package io.github.crowbett.tender.payment;

import org.jspecify.annotations.NullMarked;
