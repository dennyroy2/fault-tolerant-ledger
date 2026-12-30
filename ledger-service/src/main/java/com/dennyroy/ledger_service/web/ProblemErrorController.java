package com.dennyroy.ledger_service.web;

import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Replaces Spring Boot's /error page (Step 28). Errors raised outside a
 * controller, e.g. by Tomcat or a filter calling sendError, get the same
 * problem format as everything else, with a generic detail: no exception,
 * message, path or trace (D24).
 */
@RestController
public class ProblemErrorController implements ErrorController {

    @RequestMapping("/error")
    ResponseEntity<ProblemDetail> error(HttpServletRequest request) {
        Object code = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        HttpStatus status = code instanceof Integer i && HttpStatus.resolve(i) != null
                ? HttpStatus.resolve(i)
                : HttpStatus.INTERNAL_SERVER_ERROR;
        String detail = status.is5xxServerError()
                ? "Something went wrong on our side. It has been logged."
                : status.getReasonPhrase();
        return ResponseEntity.status(status)
                .body(ApiExceptionHandler.problem(status, ApiExceptionHandler.slug(status), status.getReasonPhrase(), detail));
    }
}
