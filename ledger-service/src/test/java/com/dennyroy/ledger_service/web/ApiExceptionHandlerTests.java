package com.dennyroy.ledger_service.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import jakarta.servlet.RequestDispatcher;

/**
 * Step 28: errors nobody planned for. They can't be provoked through the API
 * (that's the point), so the handlers are called directly.
 */
class ApiExceptionHandlerTests {

    @Test
    void anUnexpectedExceptionIsAGeneric500ThatRevealsNothing() {
        var ex = new IllegalStateException("connection to db-internal-7:5432 refused, password=hunter2");

        var problem = new ApiExceptionHandler().handleUnexpected(ex);

        assertThat(problem.getStatus()).isEqualTo(500);
        assertThat(problem.getType()).hasToString(ApiExceptionHandler.PROBLEM_BASE + "internal-error");
        assertThat(problem.getDetail()).isEqualTo("Something went wrong on our side. It has been logged.");
        assertThat(String.valueOf(problem)).doesNotContain("db-internal", "hunter2", "IllegalStateException");
    }

    @Test
    void theErrorPageIsAProblemResponseWithoutInternals() {
        var request = new MockHttpServletRequest();
        request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 500);
        request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, new RuntimeException("secret internals"));
        request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/payments");

        var response = new ProblemErrorController().error(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody().getType()).hasToString(ApiExceptionHandler.PROBLEM_BASE + "internal-server-error");
        assertThat(String.valueOf(response.getBody())).doesNotContain("secret internals", "/payments", "RuntimeException");
    }

    @Test
    void theErrorPageKeepsA4xxStatus() {
        var request = new MockHttpServletRequest();
        request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 400);

        var response = new ProblemErrorController().error(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().getDetail()).isEqualTo("Bad Request");
    }
}
