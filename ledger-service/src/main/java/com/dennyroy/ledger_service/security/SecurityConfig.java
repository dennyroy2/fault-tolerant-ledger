package com.dennyroy.ledger_service.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

import jakarta.servlet.DispatcherType;

/**
 * Step 24: the ledger is an OAuth2 resource server. Every API call needs a
 * JWT access token issued by Keycloak (client-credentials flow), and each
 * endpoint needs a specific scope:
 *
 * <pre>
 *   POST /payments        payments:write
 *   POST /accounts        accounts:write
 *   GET  /accounts/{id}   accounts:read
 *   GET  /audit/verification  audit:read (Step 27)
 *   POST /reconciliation/runs, GET /reconciliation/runs/latest  audit:read (Step 29)
 *   /actuator/health      public (Docker and the harness poll it)
 *   GET /actuator/metrics/**, /actuator/prometheus  metrics:read (Step 31)
 *   GET /payments/recent  audit:read (Step 34, the dashboard)
 *   anything else         denied
 * </pre>
 *
 * The token's signature, issuer, audience and expiry are checked by Spring
 * Security using the settings under spring.security.oauth2.resourceserver.jwt.
 * Missing or invalid token: 401. Valid token without the scope: 403.
 */
@Configuration
public class SecurityConfig {

    public static final String PAYMENTS_WRITE = "SCOPE_payments:write";
    public static final String ACCOUNTS_WRITE = "SCOPE_accounts:write";
    public static final String ACCOUNTS_READ = "SCOPE_accounts:read";
    public static final String AUDIT_READ = "SCOPE_audit:read";
    public static final String METRICS_READ = "SCOPE_metrics:read";

    @Bean
    SecurityFilterChain api(HttpSecurity http, ProblemSecurityHandlers problems) throws Exception {
        http
                .authorizeHttpRequests(auth -> auth
                        // Error responses rendered by Spring's /error page must
                        // not be turned into 401s themselves.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/metrics", "/actuator/metrics/**",
                                "/actuator/prometheus").hasAuthority(METRICS_READ)
                        .requestMatchers(HttpMethod.POST, "/payments").hasAuthority(PAYMENTS_WRITE)
                        .requestMatchers(HttpMethod.GET, "/payments/recent").hasAuthority(AUDIT_READ)
                        .requestMatchers(HttpMethod.POST, "/accounts").hasAuthority(ACCOUNTS_WRITE)
                        .requestMatchers(HttpMethod.GET, "/accounts/*").hasAuthority(ACCOUNTS_READ)
                        .requestMatchers(HttpMethod.GET, "/audit/verification").hasAuthority(AUDIT_READ)
                        .requestMatchers(HttpMethod.POST, "/reconciliation/runs").hasAuthority(AUDIT_READ)
                        .requestMatchers(HttpMethod.GET, "/reconciliation/runs/latest").hasAuthority(AUDIT_READ)
                        .anyRequest().denyAll())
                // Step 28: 401/403 carry a problem body; the Bearer header is unchanged.
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(Customizer.withDefaults())
                        .authenticationEntryPoint(problems.authenticationEntryPoint())
                        .accessDeniedHandler(problems.accessDeniedHandler()))
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(problems.authenticationEntryPoint())
                        .accessDeniedHandler(problems.accessDeniedHandler()))
                // Bearer tokens only: no sessions, no cookies, so no CSRF to defend against.
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable());
        return http.build();
    }
}
