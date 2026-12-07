package io.github.crowbett.tender.payment;

import io.github.crowbett.tender.security.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Merchant endpoints. Every call that changes a payment requires an {@code Idempotency-Key}; repeating it returns the
 * first result with {@code Idempotent-Replayed: true}.
 */
@RestController
@Validated
@RequestMapping("/api/v1/payments")
class PaymentController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String REPLAYED = "Idempotent-Replayed";
    /** Settle keeps a hold for at most 30 days. */
    static final long MAX_TIMEOUT_SECONDS = 30L * 24 * 60 * 60;

    private final Payments payments;
    private final PaymentStore store;

    PaymentController(Payments payments, PaymentStore store) {
        this.payments = payments;
        this.store = store;
    }

    /**
     * Paid from a wallet ({@code customerId}) or by card ({@code card}, a token from the card provider): exactly one. A
     * card authorisation lasts as long as the provider keeps it, so {@code timeoutSeconds} applies to wallets only.
     */
    record AuthorizeRequest(
            @Nullable UUID customerId,

            @Nullable @Size(min = 1, max = 100) @Pattern(regexp = "[A-Za-z0-9_]+", message = "must be a card token") String card,

            @Positive long amount,

            @NotBlank @Pattern(regexp = "[A-Z]{3}", message = "must be an ISO 4217 code") String currency,

            @Positive @Max(MAX_TIMEOUT_SECONDS) @Nullable Long timeoutSeconds) {

        static final long DEFAULT_TIMEOUT_SECONDS = 7L * 24 * 60 * 60;

        @AssertTrue(message = "give exactly one of customerId and card") boolean isPaidOneWay() {
            return (customerId == null) != (card == null);
        }
    }

    record CaptureRequest(@Positive @Nullable Long amount) {}

    record RefundRequest(@Positive long amount) {}

    @PostMapping
    ResponseEntity<PaymentView> authorize(
            @AuthenticationPrincipal Caller caller,
            @RequestHeader(IDEMPOTENCY_KEY) @NotBlank @Size(max = 255) String key,
            @Valid @RequestBody AuthorizeRequest request,
            UriComponentsBuilder uri) {
        long timeout =
                request.timeoutSeconds() == null ? AuthorizeRequest.DEFAULT_TIMEOUT_SECONDS : request.timeoutSeconds();
        Payments.Outcome<PaymentView> outcome = payments.authorize(
                caller.merchant(),
                key,
                new Payments.Authorize(
                        request.customerId(), request.card(), request.amount(), request.currency(), timeout));
        return respond(
                outcome,
                HttpStatus.CREATED,
                uri.path("/api/v1/payments/{id}"),
                outcome.body().id());
    }

    @PostMapping("/{id}/capture")
    ResponseEntity<PaymentView> capture(
            @AuthenticationPrincipal Caller caller,
            @RequestHeader(IDEMPOTENCY_KEY) @NotBlank @Size(max = 255) String key,
            @PathVariable UUID id,
            @Valid @RequestBody(required = false) @Nullable CaptureRequest request) {
        Long amount = request == null ? null : request.amount();
        return respond(payments.capture(caller.merchant(), key, id, amount), HttpStatus.OK, null, id);
    }

    @PostMapping("/{id}/cancel")
    ResponseEntity<PaymentView> cancel(
            @AuthenticationPrincipal Caller caller,
            @RequestHeader(IDEMPOTENCY_KEY) @NotBlank @Size(max = 255) String key,
            @PathVariable UUID id) {
        return respond(payments.cancel(caller.merchant(), key, id), HttpStatus.OK, null, id);
    }

    @PostMapping("/{id}/refunds")
    ResponseEntity<RefundView> refund(
            @AuthenticationPrincipal Caller caller,
            @RequestHeader(IDEMPOTENCY_KEY) @NotBlank @Size(max = 255) String key,
            @PathVariable UUID id,
            @Valid @RequestBody RefundRequest request,
            UriComponentsBuilder uri) {
        Payments.Outcome<RefundView> outcome = payments.refund(caller.merchant(), key, id, request.amount());
        return respond(
                outcome,
                HttpStatus.CREATED,
                uri.path("/api/v1/payments/{payment}/refunds/{id}"),
                id,
                outcome.body().id());
    }

    @GetMapping("/{id}")
    PaymentView get(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        return payments.get(caller.merchant(), id);
    }

    @GetMapping("/{id}/refunds")
    List<RefundView> refunds(@AuthenticationPrincipal Caller caller, @PathVariable UUID id) {
        payments.get(caller.merchant(), id);
        return store.refunds(id);
    }

    /** {@code created} for a first request with a new resource, 200 with the replay header for a repeat. */
    private static <T> ResponseEntity<T> respond(
            Payments.Outcome<T> outcome,
            HttpStatus created,
            @Nullable UriComponentsBuilder location,
            Object... locationVariables) {
        if (outcome.replayed()) {
            return ResponseEntity.ok().header(REPLAYED, "true").body(outcome.body());
        }
        if (location == null) {
            return ResponseEntity.status(created).body(outcome.body());
        }
        return ResponseEntity.created(location.build(locationVariables)).body(outcome.body());
    }
}
