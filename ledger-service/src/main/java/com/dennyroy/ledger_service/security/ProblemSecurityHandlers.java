package com.dennyroy.ledger_service.security;

import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.oauth2.server.resource.web.access.BearerTokenAccessDeniedHandler;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

import com.dennyroy.ledger_service.web.ApiExceptionHandler;
import com.dennyroy.ledger_service.web.ProblemWriter;

/**
 * Step 28: Spring Security's 401 and 403 responses, which were empty, get a
 * problem body like every other error (D24). The standard Bearer handlers
 * still run first, so the WWW-Authenticate header (RFC 6750: error,
 * error_description, scope) is unchanged. The body is deliberately generic;
 * why the token was rejected is in that header.
 */
@Component
public class ProblemSecurityHandlers {

    private final ProblemWriter problems;
    private final BearerTokenAuthenticationEntryPoint bearerEntryPoint = new BearerTokenAuthenticationEntryPoint();
    private final BearerTokenAccessDeniedHandler bearerDenied = new BearerTokenAccessDeniedHandler();

    public ProblemSecurityHandlers(ProblemWriter problems) {
        this.problems = problems;
    }

    public AuthenticationEntryPoint authenticationEntryPoint() {
        return (request, response, ex) -> {
            bearerEntryPoint.commence(request, response, ex);
            problems.write(response, ApiExceptionHandler.problem(HttpStatus.UNAUTHORIZED, "unauthorized",
                    "Unauthorized", "A valid access token is required. See the WWW-Authenticate header."));
        };
    }

    public AccessDeniedHandler accessDeniedHandler() {
        return (request, response, ex) -> {
            bearerDenied.handle(request, response, ex);
            problems.write(response, ApiExceptionHandler.problem(HttpStatus.FORBIDDEN, "forbidden",
                    "Forbidden", "The access token does not allow this request."));
        };
    }
}
