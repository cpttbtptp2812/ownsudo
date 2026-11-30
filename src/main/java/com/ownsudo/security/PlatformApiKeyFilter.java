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
 * Protects the legacy Studio API surface with one operator-managed platform key.
 * Agent-facing /api/v1 endpoints keep their independent per-Agent Bearer keys.
 * This is a single-admin access gate, not a multi-user RBAC system.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class PlatformApiKeyFilter extends OncePerRequestFilter {

    public static final String HEADER_NAME = "X-OwnAgent-Platform-Key";
    private final String configuredApiKey;

    public PlatformApiKeyFilter(
            @Value("${app.security.platform-api-key:}") String configuredApiKey) {
        this.configuredApiKey = configuredApiKey == null ? "" : configuredApiKey.trim();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) return true;
        String contextPath = request.getContextPath();
        String uri = request.getRequestURI();
        String path = uri.startsWith(contextPath) ? uri.substring(contextPath.length()) : uri;
        return !path.startsWith("/api/")
                || path.equals("/api/health")
                || path.startsWith("/api/v1/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        if (configuredApiKey.isBlank()) {
            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "PLATFORM_AUTH_NOT_CONFIGURED",
                    "The platform API key has not been configured by the operator");
            return;
        }

        String supplied = request.getHeader(HEADER_NAME);
        if (supplied == null || supplied.isBlank()
                || !MessageDigest.isEqual(
                    configuredApiKey.getBytes(StandardCharsets.UTF_8),
                    supplied.trim().getBytes(StandardCharsets.UTF_8))) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                    "PLATFORM_UNAUTHENTICATED",
                    "A valid OwnAgent platform access key is required");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private static void writeError(
            HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(
                "{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}}");
    }
}
