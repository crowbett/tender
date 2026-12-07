package io.github.crowbett.tender.provider;

import io.github.crowbett.tender.shared.DomainException;
import io.github.crowbett.tender.shared.ProblemType;

/** A callback whose signature is missing, wrong or too old: it may not come from the provider, so nothing is applied. */
final class CallbackRejectedException extends DomainException {

    CallbackRejectedException(String detail) {
        super(ProblemType.UNAUTHENTICATED, detail);
    }
}
