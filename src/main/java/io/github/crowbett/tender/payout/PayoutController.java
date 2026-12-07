package io.github.crowbett.tender.payout;

import io.github.crowbett.tender.security.Caller;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A merchant's payouts, newest first. */
@RestController
@RequestMapping("/api/v1/payouts")
class PayoutController {

    static final int LIMIT = 100;

    private final PayoutStore store;

    PayoutController(PayoutStore store) {
        this.store = store;
    }

    @GetMapping
    List<PayoutView> list(@AuthenticationPrincipal Caller caller) {
        return store.list(caller.merchant(), LIMIT);
    }
}
