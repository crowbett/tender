package io.github.crowbett.cardsim;

import io.github.crowbett.cardsim.Faults.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The provider's merchant API. Writes need an {@code Idempotency-Key}; a replayed answer says so in a header. */
@RestController
@RequestMapping("/v1")
class ProviderController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String REPLAYED = "Idempotent-Replayed";

    record AuthorizeRequest(
            @NotBlank @Size(max = 100) String reference,
            @NotBlank @Size(max = 100) String card,
            @Positive long amount,
            @Pattern(regexp = "[A-Z]{3}") String currency,
            @Nullable String callbackUrl) {}

    record CaptureRequest(@Nullable @Positive Long amount) {}

    record RefundRequest(
            @NotBlank @Size(max = 100) String reference,
            @Positive long amount) {}

    private final Processor processor;
    private final Faults faults;
    private final Settlements settlements;

    ProviderController(Processor processor, Faults faults, Settlements settlements) {
        this.processor = processor;
        this.faults = faults;
        this.settlements = settlements;
    }

    @PostMapping("/authorizations")
    ResponseEntity<Processor.Authorization> authorize(
            @RequestHeader(IDEMPOTENCY_KEY) @NotBlank String key, @Valid @RequestBody AuthorizeRequest request) {
        return created(processor.keyed(
                key,
                () -> faults.around(
                        request.card(),
                        Operation.AUTHORIZE,
                        () -> processor.authorize(
                                key,
                                request.reference(),
                                request.card(),
                                request.amount(),
                                request.currency(),
                                request.callbackUrl()))));
    }

    @PostMapping("/authorizations/{id}/captures")
    ResponseEntity<Processor.Authorization> capture(
            @RequestHeader(IDEMPOTENCY_KEY) @NotBlank String key,
            @PathVariable String id,
            @Valid @RequestBody CaptureRequest request) {
        return ok(processor.keyed(
                key,
                () -> faults.around(
                        processor.find(id).card(),
                        Operation.CAPTURE,
                        () -> processor.capture(key, id, request.amount()))));
    }

    @PostMapping("/authorizations/{id}/voids")
    ResponseEntity<Processor.Authorization> voidAuthorization(
            @RequestHeader(IDEMPOTENCY_KEY) @NotBlank String key, @PathVariable String id) {
        return ok(processor.keyed(
                key,
                () -> faults.around(
                        processor.find(id).card(), Operation.VOID, () -> processor.voidAuthorization(key, id))));
    }

    @PostMapping("/authorizations/{id}/refunds")
    ResponseEntity<Processor.Refund> refund(
            @RequestHeader(IDEMPOTENCY_KEY) @NotBlank String key,
            @PathVariable String id,
            @Valid @RequestBody RefundRequest request) {
        return created(processor.keyed(
                key,
                () -> faults.around(
                        processor.find(id).card(),
                        Operation.REFUND,
                        () -> processor.refund(key, id, request.reference(), request.amount()))));
    }

    @GetMapping("/authorizations/{id}")
    Processor.Authorization get(@PathVariable String id) {
        return faults.around(processor.find(id).card(), Operation.QUERY, () -> processor.find(id));
    }

    /** Finds authorisations by the merchant's reference, so a merchant that timed out can learn what happened. */
    @GetMapping("/authorizations")
    List<Processor.Authorization> byReference(@RequestParam String reference) {
        List<Processor.Authorization> found = processor.findByReference(reference);
        return found.isEmpty()
                ? found
                : faults.around(found.getFirst().card(), Operation.QUERY, () -> processor.findByReference(reference));
    }

    @GetMapping("/refunds")
    List<Processor.Refund> refundsByReference(@RequestParam String reference) {
        return processor.refundsByReference(reference);
    }

    /** Settlement files cut for {@code currency} with their control totals, oldest first; after {@code after} if given. */
    @GetMapping("/settlement-files")
    List<Settlements.Summary> settlementFiles(@RequestParam String currency, @RequestParam @Nullable String after) {
        List<Settlements.Summary> files = settlements.files(currency);
        if (after == null) {
            return files;
        }
        for (int i = 0; i < files.size(); i++) {
            if (files.get(i).id().equals(after)) {
                return files.subList(i + 1, files.size());
            }
        }
        throw new CardsimException(
                HttpStatus.NOT_FOUND, "not-found", "No settlement file " + after + " in " + currency);
    }

    @GetMapping(value = "/settlement-files/{id}", produces = "text/csv")
    String settlementFile(@PathVariable String id) {
        return settlements
                .csv(id)
                .orElseThrow(() -> new CardsimException(HttpStatus.NOT_FOUND, "not-found", "No settlement file " + id));
    }

    private static <T> ResponseEntity<T> created(Processor.Answer<T> answer) {
        return ResponseEntity.status(answer.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header(REPLAYED, Boolean.toString(answer.replayed()))
                .body(answer.body());
    }

    private static <T> ResponseEntity<T> ok(Processor.Answer<T> answer) {
        return ResponseEntity.ok()
                .header(REPLAYED, Boolean.toString(answer.replayed()))
                .body(answer.body());
    }
}
