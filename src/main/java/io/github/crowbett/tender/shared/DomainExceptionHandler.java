package io.github.crowbett.tender.shared;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class DomainExceptionHandler {

    @ExceptionHandler
    ProblemDetail handle(DomainException ex) {
        ProblemType type = ex.type();
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatusCode.valueOf(type.status()));
        problem.setType(type.uri());
        problem.setTitle(type.title());
        problem.setDetail(ex.getMessage());
        ex.properties().forEach(problem::setProperty);
        return problem;
    }
}
