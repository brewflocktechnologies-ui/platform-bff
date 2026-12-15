package com.brewflock.platformbff.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Set;

/**
 * A second line behind the CSRF token: a browser says where a write came from, and a page of another site is
 * refused. A request without an Origin (a command-line client) still needs the CSRF token.
 */
class OriginFilter extends OncePerRequestFilter {

    private static final Set<String> SAFE = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    private final List<String> allowedOrigins;

    OriginFilter(List<String> allowedOrigins) {
        this.allowedOrigins = allowedOrigins == null ? List.of() : allowedOrigins;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!SAFE.contains(request.getMethod())) {
            String origin = request.getHeader("Origin");
            boolean crossSite = "cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"));
            if (crossSite || (origin != null && !allowedOrigins.contains(origin))) {
                Problems.write(response, HttpStatus.FORBIDDEN, "Forbidden", "This request is not allowed from here.",
                        "ORIGIN_NOT_ALLOWED");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
