package io.github.crowbett.tender.provider;

import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;

/** The provider's merchant API, as a Spring HTTP interface. */
@HttpExchange("/v1")
interface ProviderApi {

    String IDEMPOTENCY_KEY = "Idempotency-Key";

    record Authorize(
            String reference,
            String card,
            long amount,
            String currency,
            @Nullable String callbackUrl) {}

    record Capture(long amount) {}

    record Refund(String reference, long amount) {}

    @PostExchange("/authorizations")
    ProviderAuthorization authorize(@RequestHeader(IDEMPOTENCY_KEY) String key, @RequestBody Authorize request);

    @PostExchange("/authorizations/{id}/captures")
    ProviderAuthorization capture(
            @RequestHeader(IDEMPOTENCY_KEY) String key, @PathVariable String id, @RequestBody Capture request);

    @PostExchange("/authorizations/{id}/voids")
    ProviderAuthorization voidAuthorization(@RequestHeader(IDEMPOTENCY_KEY) String key, @PathVariable String id);

    @PostExchange("/authorizations/{id}/refunds")
    ProviderRefund refund(
            @RequestHeader(IDEMPOTENCY_KEY) String key, @PathVariable String id, @RequestBody Refund request);

    @GetExchange("/authorizations/{id}")
    ProviderAuthorization authorization(@PathVariable String id);

    @GetExchange("/authorizations")
    List<ProviderAuthorization> authorizations(@RequestParam String reference);

    @GetExchange("/refunds")
    List<ProviderRefund> refunds(@RequestParam String reference);

    @GetExchange("/settlement-files")
    List<ProviderSettlementFile> settlementFiles(
            @RequestParam String currency, @RequestParam(required = false) @Nullable String after);

    @GetExchange(url = "/settlement-files/{id}", accept = "text/csv")
    String settlementFile(@PathVariable String id);
}
