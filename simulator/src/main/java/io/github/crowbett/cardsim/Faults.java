package io.github.crowbett.cardsim;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * What a test has told the simulator to do wrong, per card, and how many requests each card's operations received.
 * Keyed by card so tests sharing one simulator never trip each other's faults.
 */
@Component
class Faults {

    enum Operation {
        AUTHORIZE,
        CAPTURE,
        VOID,
        REFUND,
        QUERY
    }

    enum Mode {
        /** Answer 503 without acting. */
        FAIL,
        /** Refuse with a 422 without acting, as an issuer refusing a refund to a closed card does. */
        REJECT,
        /** Wait, then act and answer. */
        SLOW,
        /** Act, then wait before answering: the caller times out not knowing it succeeded. */
        TIMEOUT_AFTER_ACTING
    }

    record Fault(Operation operation, Mode mode, Duration delay, int times) {}

    /** What goes wrong with a card's lines in the next settlement file for their currency. */
    enum SettlementFault {
        /** Leave them out: they wait for the file after. */
        OMIT,
        /** Pay one minor unit more than happened. */
        MISSTATE,
        /** Put each in twice. */
        DUPLICATE
    }

    /** How callbacks for a card are delivered: twice each, and after a delay. */
    record CallbackMode(boolean duplicate, Duration delay) {
        static final CallbackMode NORMAL = new CallbackMode(false, Duration.ZERO);
    }

    private final Map<String, List<Fault>> faults = new HashMap<>();
    private final Map<String, CallbackMode> callbackModes = new HashMap<>();
    private final Map<String, Map<Operation, Integer>> requests = new HashMap<>();
    private final Map<String, SettlementFault> settlementFaults = new HashMap<>();

    synchronized void add(String card, Fault fault) {
        faults.computeIfAbsent(card, c -> new ArrayList<>()).add(fault);
    }

    synchronized void clear(String card) {
        faults.remove(card);
    }

    synchronized void callbacks(String card, CallbackMode mode) {
        callbackModes.put(card, mode);
    }

    synchronized CallbackMode callbacks(String card) {
        return callbackModes.getOrDefault(card, CallbackMode.NORMAL);
    }

    synchronized void settlement(String card, SettlementFault fault) {
        settlementFaults.put(card, fault);
    }

    /** The card's settlement fault, if it has one, now used up. */
    synchronized @Nullable SettlementFault takeSettlement(String card) {
        return settlementFaults.remove(card);
    }

    synchronized Map<Operation, Integer> requests(String card) {
        Map<Operation, Integer> counts = new EnumMap<>(Operation.class);
        counts.putAll(requests.getOrDefault(card, Map.of()));
        return counts;
    }

    /** Counts the request, then runs {@code action} with whatever fault the card has for {@code operation}. */
    <T> T around(String card, Operation operation, Supplier<T> action) {
        Fault fault = take(card, operation);
        if (fault == null) {
            return action.get();
        }
        return switch (fault.mode()) {
            case FAIL -> throw new CardsimException(HttpStatus.SERVICE_UNAVAILABLE, "unavailable", "Told to fail");
            case REJECT -> throw new CardsimException(HttpStatus.UNPROCESSABLE_CONTENT, "rejected", "Told to reject");
            case SLOW -> {
                sleep(fault.delay());
                yield action.get();
            }
            case TIMEOUT_AFTER_ACTING -> {
                T result = action.get();
                sleep(fault.delay());
                yield result;
            }
        };
    }

    private synchronized @Nullable Fault take(String card, Operation operation) {
        requests.computeIfAbsent(card, c -> new EnumMap<>(Operation.class)).merge(operation, 1, Integer::sum);
        List<Fault> list = faults.get(card);
        if (list == null) {
            return null;
        }
        for (Iterator<Fault> it = list.iterator(); it.hasNext(); ) {
            Fault fault = it.next();
            if (fault.operation() == operation) {
                it.remove();
                if (fault.times() > 1) {
                    list.add(new Fault(fault.operation(), fault.mode(), fault.delay(), fault.times() - 1));
                }
                return fault;
            }
        }
        return null;
    }

    private static void sleep(Duration delay) {
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
