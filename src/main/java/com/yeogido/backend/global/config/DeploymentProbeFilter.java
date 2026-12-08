package com.yeogido.backend.global.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@ConditionalOnProperty("app.deployment.slot")
class DeploymentProbeFilter extends OncePerRequestFilter {
    private static final Pattern NONCE = Pattern.compile("[0-9a-f]{16}");
    private final String slot;

    DeploymentProbeFilter(@Value("${app.deployment.slot}") String slot) {
        this.slot = slot;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"GET".equals(request.getMethod())
                || !request.getRequestURI().equals(request.getContextPath() + "/api/v1/terms");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String nonce = request.getParameter("deploymentProbe");
        if (nonce != null && NONCE.matcher(nonce).matches()) {
            response.setHeader("Cache-Control", "no-store");
            response.setHeader("X-Yeogido-Deployment-Probe", slot + ":" + nonce);
        }
        filterChain.doFilter(request, response);
    }
}
