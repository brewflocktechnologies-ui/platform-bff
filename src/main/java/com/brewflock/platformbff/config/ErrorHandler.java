package com.brewflock.platformbff.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Spring MVC's own refusals (404, 405, 400 ...) are problems already; ours and anything unexpected are made here. */
@RestControllerAdvice
class ErrorHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ErrorHandler.class);

    @ExceptionHandler(BffException.class)
    ResponseEntity<ProblemDetail> refused(BffException e) {
        return reply(Problems.of(e.status(), e.status().getReasonPhrase(), e.getMessage(), e.code()));
    }

    // Nothing else leaves the service as detail, and no request content reaches the log
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception e) {
        log.error("Unexpected error: {}", e.getClass().getName());
        return reply(Problems.of(HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error",
                "Something went wrong.", "INTERNAL_ERROR"));
    }

    private static ResponseEntity<ProblemDetail> reply(ProblemDetail problem) {
        return ResponseEntity.status(problem.getStatus()).header("Cache-Control", "no-store")
                .contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }
}
