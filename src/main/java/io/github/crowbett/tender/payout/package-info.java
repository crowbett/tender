/**
 * Merchant payouts. Once a day each merchant is paid out its available balance in settle less the card money the
 * network has not paid tender yet, from its settle account to tender's payouts account, where money leaves the ledger
 * for the merchant's bank. A payout is recorded before its settle transfer, keyed from its id and finished by recovery,
 * and a database constraint allows one per merchant per day, however many instances run the job.
 */
@NullMarked
package io.github.crowbett.tender.payout;

import org.jspecify.annotations.NullMarked;
