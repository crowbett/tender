package io.github.crowbett.tender.payment;

/** How a payment is paid: from a wallet in settle, or by a card through the provider. */
public enum PaymentMethod {
    WALLET,
    CARD
}
