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
 * Adds a separate credential boundary for Local Worker operations.
 * Agent API keys identify and scope the Agent; this key proves the caller is an
 * explicitly provisioned Worker process.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class WorkerApiKeyFilter extends OncePerRequestFilter {

    private final String configuredWorkerApiKey;

    public WorkerApiKeyFilter(@Value("${app.security.worker-api-key:}") String configuredWorkerApiKey) {
        this.configuredWorkerApiKey = configuredWorkerApiKey;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(request.getContextPath() + "/api/v1/worker/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        if (configuredWorkerApiKey == null || configuredWorkerApiKey.length() < 32) {
            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                    "WORKER_AUTH_NOT_CONFIGURED", "Worker authentication is not configured on this server");
            return;
        }

        String provided = request.getHeader("X-OwnAgent-Worker-Key");
        boolean valid = provided != null && MessageDigest.isEqual(
                configuredWorkerApiKey.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
        if (!valid) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                    "WORKER_UNAUTHENTICATED", "A valid OwnAgent Worker key is required");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private void writeError(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}}");
    }
}
