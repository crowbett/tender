package io.github.crowbett.tender.provider;

/** Where an authorisation stands at the provider. */
public enum ProviderStatus {
    AUTHORIZED,
    DECLINED,
    CAPTURED,
    VOIDED,
    EXPIRED
}
