package com.fintech.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.platform.error.ErrorCode;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Writes RFC 7807 Problem Details JSON responses directly from reactive filters and security handlers.
 */
@Component
public class GatewayProblemWriter {

    public static final String CORRELATION_ID_HEADER = "X-Correlation-Id";
    private static final MediaType PROBLEM_JSON = MediaType.parseMediaType("application/problem+json");

    private final ObjectMapper objectMapper;

    public GatewayProblemWriter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public Mono<Void> write(ServerWebExchange exchange, ErrorCode errorCode, String detail) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(errorCode.getHttpStatus());
        response.getHeaders().setContentType(PROBLEM_JSON);

        String correlationId = response.getHeaders().getFirst(CORRELATION_ID_HEADER);
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = exchange.getRequest().getHeaders().getFirst(CORRELATION_ID_HEADER);
            if (correlationId != null && !correlationId.isBlank()) {
                response.getHeaders().set(CORRELATION_ID_HEADER, correlationId);
            }
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "https://fintech.local/errors/" + toSlug(errorCode));
        body.put("title", errorCode.getDefaultTitle());
        body.put("status", errorCode.getHttpStatus().value());
        body.put("code", errorCode.name());
        body.put("detail", detail != null ? detail : errorCode.getDefaultTitle());
        if (correlationId != null && !correlationId.isBlank()) {
            body.put("correlationId", correlationId);
        }
        body.put("errors", List.of());

        byte[] bytes;
        try {
            bytes = objectMapper.writeValueAsBytes(body);
        } catch (Exception ex) {
            String fallback = "{\"code\":\"" + errorCode.name() + "\",\"status\":"
                    + errorCode.getHttpStatus().value() + "}";
            bytes = fallback.getBytes(StandardCharsets.UTF_8);
        }

        DataBuffer buffer = response.bufferFactory().wrap(bytes);
        return response.writeWith(Mono.just(buffer));
    }

    private static String toSlug(ErrorCode code) {
        return code.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
}
