package com.anvil.backend.sync;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Allows plain HTTP for localhost demos only; remote relay traffic must use TLS. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class RelayHttpsEnforcementFilter extends OncePerRequestFilter {
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/sync/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!request.isSecure() && !isLoopback(request.getRemoteAddr())) {
            response.sendError(426, "HTTPS is required for relay requests from non-localhost clients");
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean isLoopback(String address) {
        try { return address != null && InetAddress.getByName(address).isLoopbackAddress(); }
        catch (Exception e) { return false; }
    }
}
