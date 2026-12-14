package com.rathan.riskmonitor.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Rejects requests that did not come through CloudFront. CloudFront adds a secret
 * X-Origin-Verify header to every origin request; anything reaching the service without it
 * (someone hitting the instance or load balancer directly) gets 403. Health probes are exempt so
 * the orchestrator can still check the container. Disabled when no token is configured (local).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class OriginVerifyFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Origin-Verify";

    private final byte[] expected;

    public OriginVerifyFilter(@Value("${app.security.origin-verify-token:}") String token) {
        this.expected = token == null ? new byte[0] : token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return expected.length == 0 || request.getRequestURI().startsWith("/actuator/health");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String supplied = request.getHeader(HEADER);
        // Constant-time comparison so the token cannot be guessed byte by byte from timing
        if (supplied != null && MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"status\":403,\"error\":\"Forbidden\","
                + "\"message\":\"Direct access to the origin is not allowed\",\"requestId\":\""
                + RequestIdFilter.currentRequestId() + "\"}");
    }
}
