package io.github.crowbett.tender.merchant;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

/** Operator endpoints: open merchants (each with its API key) and wallet customers. */
@RestController
@RequestMapping("/api/v1")
class PartyController {

    private final Parties parties;

    PartyController(Parties parties) {
        this.parties = parties;
    }

    record OpenParty(
            @NotBlank @Size(max = 100) String name,

            @NotBlank @Pattern(regexp = "[A-Z]{3}", message = "must be an ISO 4217 code") String currency) {}

    record MerchantResponse(
            UUID id, String name, String currency, UUID settleAccountId, Instant createdAt, String apiKey) {}

    record CustomerResponse(
            UUID id, String name, String currency, UUID settleAccountId, Instant createdAt, long availableBalance) {}

    @PostMapping("/merchants")
    ResponseEntity<MerchantResponse> openMerchant(@Valid @RequestBody OpenParty request, UriComponentsBuilder uri) {
        Parties.NewMerchant created = parties.openMerchant(request.name(), request.currency());
        Party merchant = created.merchant();
        return ResponseEntity.created(uri.path("/api/v1/merchants/{id}").build(merchant.id()))
                .body(new MerchantResponse(
                        merchant.id(),
                        merchant.name(),
                        merchant.currency(),
                        merchant.settleAccountId(),
                        merchant.createdAt(),
                        created.apiKey()));
    }

    @PostMapping("/customers")
    ResponseEntity<CustomerResponse> openCustomer(@Valid @RequestBody OpenParty request, UriComponentsBuilder uri) {
        Party customer = parties.openCustomer(request.name(), request.currency());
        return ResponseEntity.created(uri.path("/api/v1/customers/{id}").build(customer.id()))
                .body(response(customer, 0));
    }

    @GetMapping("/customers/{id}")
    CustomerResponse customer(@PathVariable UUID id) {
        Party customer = parties.customer(id);
        return response(customer, parties.availableBalance(customer));
    }

    private static CustomerResponse response(Party customer, long availableBalance) {
        return new CustomerResponse(
                customer.id(),
                customer.name(),
                customer.currency(),
                customer.settleAccountId(),
                customer.createdAt(),
                availableBalance);
    }
}
