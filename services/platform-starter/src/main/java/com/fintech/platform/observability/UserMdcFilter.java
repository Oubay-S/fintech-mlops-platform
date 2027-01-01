package com.fintech.platform.observability;

import com.fintech.platform.correlation.CorrelationContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Adds a SHA-256 hashed {@code userId} (first 16 hex chars) to SLF4J MDC for authenticated requests.
 * Runs after Spring Security's filter chain so the authenticated principal is already resolved.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 10)
public class UserMdcFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean added = false;
        if (auth != null && auth.isAuthenticated() && auth.getName() != null
                && !"anonymousUser".equals(auth.getName())) {
            CorrelationContext.setHashedUserId(auth.getName());
            added = true;
        }
        try {
            filterChain.doFilter(request, response);
        } finally {
            if (added) {
                MDC.remove(CorrelationContext.USER_ID_MDC_KEY);
            }
        }
    }
}
