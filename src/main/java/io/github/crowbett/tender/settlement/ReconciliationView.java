package io.github.crowbett.tender.settlement;

/**
 * Clearing's balance in settle beside what tender's records say it should be, in minor units of {@code currency}.
 * Clearing is debited as card captures are credited to merchants and credited back by refunds and by each settlement
 * file, so it should hold minus what is still unsettled, plus what open discrepancies moved it, less what files still
 * posting will add. {@code difference} is the balance less that; anything but zero, with no file, write-off or payment
 * operation in flight, is money tender cannot account for.
 */
record ReconciliationView(
        String currency,
        long clearingBalance,
        long expectedBalance,
        long difference,
        long unsettledCaptures,
        long unsettledRefunds,
        long openDiscrepancies,
        int filesPosting,
        int writeOffsInFlight) {}
