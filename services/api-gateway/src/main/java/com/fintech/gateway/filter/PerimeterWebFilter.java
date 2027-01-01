package com.fintech.gateway.filter;

import com.fintech.gateway.config.GatewayProperties;
import com.fintech.platform.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Highest-precedence perimeter filter running before Spring Security and Gateway routing:
 * 1. Injects or propagates X-Correlation-Id on both request and response (including error responses).
 * 2. Strips client-supplied identity / internal headers to prevent spoofing.
 * 3. Strictly blocks /internal/** (including /api/v1/internal/**, double-encoded, and dot-segment traversals) with 403.
 * 4. Optionally strips the leading "/api/v1" prefix so clients using "/api/v1/..." route cleanly to unprefixed services.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PerimeterWebFilter implements WebFilter {

    private static final Logger log = LoggerFactory.getLogger(PerimeterWebFilter.class);

    static final String API_V1_PREFIX = "/api/v1";
    private static final int MAX_CORRELATION_ID_LENGTH = 128;

    static final List<String> STRIPPED_HEADERS = List.of(
            "X-User-Id",
            "X-User-Role",
            "X-User-Roles",
            "X-Auth-User",
            "X-Service-Id",
            "X-Internal-Api-Key"
    );

    private final GatewayProperties properties;
    private final GatewayProblemWriter problemWriter;

    public PerimeterWebFilter(GatewayProperties properties, GatewayProblemWriter problemWriter) {
        this.properties = properties;
        this.problemWriter = problemWriter;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();

        // 1. Correlation ID (sanitized to prevent header injection / excessive lengths)
        String correlationId = resolveCorrelationId(request.getHeaders().getFirst(GatewayProblemWriter.CORRELATION_ID_HEADER));
        exchange.getResponse().getHeaders().set(GatewayProblemWriter.CORRELATION_ID_HEADER, correlationId);
        exchange.getResponse().beforeCommit(() -> {
            exchange.getResponse().getHeaders().set(GatewayProblemWriter.CORRELATION_ID_HEADER, correlationId);
            return Mono.empty();
        });

        // 2. Strip spoofable client-supplied identity and internal headers
        ServerHttpRequest.Builder mutatedBuilder = request.mutate()
                .headers(headers -> {
                    for (String header : STRIPPED_HEADERS) {
                        headers.remove(header);
                    }
                    headers.set(GatewayProblemWriter.CORRELATION_ID_HEADER, correlationId);
                });

        // 3. Inspect raw + normalized decoded path and strictly block /internal/**
        String rawPath = request.getURI().getRawPath();
        if (isBlockedInternalPath(rawPath)) {
            log.warn("Blocked external access to internal path '{}' [correlationId={}]", rawPath, correlationId);
            return problemWriter.write(
                    exchange.mutate().request(mutatedBuilder.build()).build(),
                    ErrorCode.FORBIDDEN,
                    "Internal endpoints are not accessible through the API Gateway"
            );
        }

        // 4. Bridge V2.3 /api/v1/** prefix to unprefixed downstream Spring Boot controllers
        String canonicalPath = rawPath;
        if (properties.isStripApiV1Prefix() && rawPath != null) {
            if (rawPath.equals(API_V1_PREFIX) || rawPath.equals(API_V1_PREFIX + "/")) {
                canonicalPath = "/";
            } else if (rawPath.startsWith(API_V1_PREFIX + "/")) {
                canonicalPath = rawPath.substring(API_V1_PREFIX.length());
            }
            if (!canonicalPath.equals(rawPath)) {
                mutatedBuilder.path(canonicalPath);
            }
        }

        ServerHttpRequest mutatedRequest = mutatedBuilder.build();
        return chain.filter(exchange.mutate().request(mutatedRequest).build());
    }

    static boolean isBlockedInternalPath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return false;
        }
        String decoded = decodeRepeatedly(rawPath);
        // Normalize backslashes and repeated slashes before resolving dot-segments
        String cleaned = decoded.replace('\\', '/').replaceAll("/{2,}", "/");
        String normalized;
        try {
            normalized = URI.create("http://localhost" + (cleaned.startsWith("/") ? cleaned : "/" + cleaned))
                    .normalize()
                    .getRawPath();
        } catch (Exception e) {
            // Malformed URI path attempting bypass — block defensively if it mentions "internal"
            return cleaned.toLowerCase(Locale.ROOT).contains("/internal");
        }
        if (normalized == null) {
            return true;
        }
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.equals("/internal") || lower.startsWith("/internal/")) {
            return true;
        }
        if (lower.equals("/api/v1/internal") || lower.startsWith("/api/v1/internal/")) {
            return true;
        }
        return lower.equals("/api/internal") || lower.startsWith("/api/internal/");
    }

    private static String decodeRepeatedly(String input) {
        String current = input;
        for (int i = 0; i < 3; i++) {
            try {
                String next = URLDecoder.decode(current, StandardCharsets.UTF_8);
                if (next.equals(current)) {
                    break;
                }
                current = next;
            } catch (IllegalArgumentException e) {
                break;
            }
        }
        return current;
    }

    private static String resolveCorrelationId(String incoming) {
        if (incoming == null || incoming.isBlank()) {
            return UUID.randomUUID().toString();
        }
        String trimmed = incoming.trim();
        if (trimmed.length() > MAX_CORRELATION_ID_LENGTH || trimmed.contains("\r") || trimmed.contains("\n")) {
            return UUID.randomUUID().toString();
        }
        return trimmed;
    }
}
