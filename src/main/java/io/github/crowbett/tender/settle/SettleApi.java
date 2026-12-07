package io.github.crowbett.tender.settle;

import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;

/** The part of settle's HTTP API tender uses, as a Spring HTTP interface. */
@HttpExchange(url = "/api/v1", accept = "application/json", contentType = "application/json")
interface SettleApi {

    String IDEMPOTENCY_KEY = "Idempotency-Key";

    record OpenAccount(String name, String currency, String kind) {}

    record CreateTransfer(
            UUID sourceAccountId,
            UUID destinationAccountId,
            long amount,
            String currency,
            @Nullable String description,
            @Nullable Boolean pending,
            @Nullable Long timeoutSeconds) {}

    record PostPending(@Nullable Long amount) {}

    @PostExchange("/accounts")
    SettleAccount openAccount(@RequestBody OpenAccount request);

    @GetExchange("/accounts/{id}")
    SettleAccount account(@PathVariable UUID id);

    @PostExchange("/transfers")
    SettleTransfer createTransfer(@RequestHeader(IDEMPOTENCY_KEY) String key, @RequestBody CreateTransfer request);

    @PostExchange("/transfers/{id}/post")
    SettleTransfer post(
            @RequestHeader(IDEMPOTENCY_KEY) String key, @PathVariable UUID id, @RequestBody PostPending request);

    @PostExchange("/transfers/{id}/void")
    SettleTransfer voidPending(@RequestHeader(IDEMPOTENCY_KEY) String key, @PathVariable UUID id);
}
