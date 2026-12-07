package io.github.crowbett.cardsim;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Test controls: tell a card to misbehave, see what a card was asked to do, expire an authorisation, and cut a
 * settlement file now.
 */
@RestController
@RequestMapping("/sim")
class ControlController {

    record FaultRequest(
            @NotNull Faults.Operation operation,
            @NotNull Faults.Mode mode,
            @PositiveOrZero long delayMillis,
            @Positive int times) {}

    record CallbackRequest(
            boolean duplicate, @PositiveOrZero long delayMillis) {}

    /** What a card was asked to do: requests received per operation, and authorisations and refunds made. */
    record CardActivity(Map<Faults.Operation, Integer> requests, long authorizations, long refunds) {}

    record SettlementFaultRequest(@NotNull Faults.SettlementFault fault) {}

    private final Faults faults;
    private final Processor processor;
    private final Settlements settlements;

    ControlController(Faults faults, Processor processor, Settlements settlements) {
        this.faults = faults;
        this.processor = processor;
        this.settlements = settlements;
    }

    /** Cuts a settlement file of everything unsettled in {@code currency} now, as the provider does each day. */
    @PostMapping("/settlements")
    @ResponseStatus(HttpStatus.CREATED)
    Settlements.Summary settle(@RequestParam String currency) {
        return settlements.cut(currency);
    }

    @PutMapping("/cards/{card}/settlement-fault")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void settlementFault(@PathVariable String card, @Valid @RequestBody SettlementFaultRequest request) {
        faults.settlement(card, request.fault());
    }

    @PostMapping("/cards/{card}/faults")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void fault(@PathVariable String card, @Valid @RequestBody FaultRequest request) {
        faults.add(
                card,
                new Faults.Fault(
                        request.operation(),
                        request.mode(),
                        Duration.ofMillis(request.delayMillis()),
                        request.times()));
    }

    @DeleteMapping("/cards/{card}/faults")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void clear(@PathVariable String card) {
        faults.clear(card);
    }

    @PutMapping("/cards/{card}/callbacks")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void callbacks(@PathVariable String card, @RequestBody CallbackRequest request) {
        faults.callbacks(card, new Faults.CallbackMode(request.duplicate(), Duration.ofMillis(request.delayMillis())));
    }

    @GetMapping("/cards/{card}")
    CardActivity activity(@PathVariable String card) {
        return new CardActivity(faults.requests(card), processor.authorizationsFor(card), processor.refundsFor(card));
    }

    @PostMapping("/authorizations/{id}/expire")
    Processor.Authorization expire(@PathVariable String id) {
        return processor.expire(id);
    }
}
