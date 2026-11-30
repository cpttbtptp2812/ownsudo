package com.ownsudo.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Protects the legacy platform API. Agent-facing /api/v1 routes have their own
 * Agent API-key filter; the public health probe is intentionally unauthenticated.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class PlatformAdminApiKeyFilter extends OncePerRequestFilter {

    public static final String HEADER_NAME = "X-OwnAgent-Admin-Key";
    private final String configuredApiKey;

    public PlatformAdminApiKeyFilter(
            @Value("${app.security.admin-api-key:}") String configuredApiKey) {
        this.configuredApiKey = configuredApiKey == null ? "" : configuredApiKey;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) return true;

        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }

        return !path.startsWith("/api/")
                || "/api/health".equals(path)
                || path.startsWith("/api/v1/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        if (configuredApiKey.length() < 32) {
            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "ADMIN_AUTH_NOT_CONFIGURED",
                    "Platform admin authentication requires a key with at least 32 characters");
            return;
        }

        String suppliedKey = request.getHeader(HEADER_NAME);
        if (suppliedKey == null || suppliedKey.isBlank()
                || !MessageDigest.isEqual(
                        configuredApiKey.getBytes(StandardCharsets.UTF_8),
                        suppliedKey.trim().getBytes(StandardCharsets.UTF_8))) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                    "ADMIN_UNAUTHENTICATED",
                    "A valid OwnAgent platform admin key is required");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private void writeError(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"error\":{\"code\":\"" + code
                + "\",\"message\":\"" + message + "\"}}");
    }
}
