package io.github.crowbett.cardsim;

import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;

/** A refusal, rendered as an RFC 9457 problem whose type ends in {@code slug}. */
final class CardsimException extends ErrorResponseException {

    private final String slug;

    CardsimException(HttpStatus status, String slug, String detail) {
        super(status, problem(status, slug, detail), null);
        this.slug = slug;
    }

    boolean is(String slug) {
        return this.slug.equals(slug);
    }

    private static ProblemDetail problem(HttpStatus status, String slug, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("/problems/" + slug));
        return problem;
    }
}
