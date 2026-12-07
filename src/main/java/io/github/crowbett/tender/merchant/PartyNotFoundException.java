package io.github.crowbett.tender.merchant;

import io.github.crowbett.tender.shared.DomainException;
import io.github.crowbett.tender.shared.ProblemType;
import java.util.UUID;

public final class PartyNotFoundException extends DomainException {

    PartyNotFoundException(String kind, UUID id) {
        super(ProblemType.NOT_FOUND, kind + " " + id + " not found");
    }
}
