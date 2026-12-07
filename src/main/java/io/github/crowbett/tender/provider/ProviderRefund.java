package io.github.crowbett.tender.provider;

/** A refund the provider made, to the card behind {@code authorizationId}. */
public record ProviderRefund(String id, String authorizationId, String reference, long amount) {}
