package io.github.crowbett.tender.settlement;

import io.github.crowbett.tender.provider.ProviderUnavailableException;
import io.github.crowbett.tender.settle.SettleRejectedException;
import io.github.crowbett.tender.settle.SettleUnavailableException;
import io.github.crowbett.tender.shared.DomainException;
import io.github.crowbett.tender.shared.ProblemType;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator endpoints: import the provider's new settlement files now, rather than wait for the scheduled run; list the
 * files and the discrepancies they found, and write a discrepancy off; and reconcile clearing in settle with tender's
 * records.
 */
@RestController
@RequestMapping("/api/v1")
class SettlementController {

    private static final String CURRENCY = "[A-Z]{3}";

    /** The files an import brought in, posted unless settle has not answered yet. */
    record Imported(List<SettlementFileView> files) {}

    private static final class Unavailable extends DomainException {
        Unavailable(ProblemType type, String detail) {
            super(type, detail);
        }
    }

    private final SettlementImporter importer;
    private final SettlementStore store;
    private final Reconciliation reconciliation;
    private final WriteOffs writeOffs;

    SettlementController(
            SettlementImporter importer, SettlementStore store, Reconciliation reconciliation, WriteOffs writeOffs) {
        this.importer = importer;
        this.store = store;
        this.reconciliation = reconciliation;
        this.writeOffs = writeOffs;
    }

    @PostMapping("/settlement-files/import")
    Imported importNow(@RequestParam @Pattern(regexp = CURRENCY) String currency) {
        try {
            return new Imported(importer.importNew(currency).stream()
                    .map(id -> store.file(id).orElseThrow())
                    .toList());
        } catch (ProviderUnavailableException e) {
            throw new Unavailable(
                    ProblemType.PROVIDER_UNAVAILABLE, "The card provider has not answered: " + e.getMessage());
        } catch (SettleUnavailableException | SettleRejectedException e) {
            throw new Unavailable(
                    ProblemType.SETTLE_UNAVAILABLE, "Settle could not open settlement accounts: " + e.getMessage());
        }
    }

    @GetMapping("/settlement-files")
    List<SettlementFileView> files(@RequestParam @Pattern(regexp = CURRENCY) String currency) {
        return store.files(currency);
    }

    @GetMapping("/settlement-discrepancies")
    List<DiscrepancyView> discrepancies(@RequestParam @Pattern(regexp = CURRENCY) String currency) {
        return store.discrepancies(currency);
    }

    /** Writes a discrepancy off to the adjustments account; WRITING_OFF in the answer means settle has yet to answer. */
    @PostMapping("/settlement-discrepancies/{id}/write-off")
    DiscrepancyView writeOff(@PathVariable UUID id) {
        return writeOffs.writeOff(id);
    }

    @GetMapping("/reconciliation/{currency}")
    ReconciliationView reconcile(@PathVariable @Pattern(regexp = CURRENCY) String currency) {
        try {
            return reconciliation.report(currency);
        } catch (SettleUnavailableException e) {
            throw new Unavailable(ProblemType.SETTLE_UNAVAILABLE, "Settle has not answered: " + e.getMessage());
        }
    }
}
