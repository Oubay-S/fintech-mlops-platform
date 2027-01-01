package com.fintech.gateway.filter;

import com.fintech.gateway.config.GatewayProperties;
import com.fintech.platform.error.ErrorCode;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.security.Principal;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * In-memory Bucket4j rate limiter applied per Gateway replica (Plan V2.3 §10.4).
 * Runs as a GlobalFilter (after Spring Security), so authenticated user IDs are available from Principal.
 * Approximate across replicas by design; all thresholds are configurable via environment variables.
 */
@Component
public class RateLimitGlobalFilter implements GlobalFilter, Ordered {

    public static final String RATE_LIMITED_METRIC = "fintech_gateway_rate_limited_total";

    private record Rule(String name, long capacity, Duration window, boolean perIp) {
    }

    private final GatewayProperties properties;
    private final GatewayProblemWriter problemWriter;
    private final MeterRegistry meterRegistry;
    private final Map<String, Bucket> buckets;
    private final ConcurrentMap<String, Counter> counters = new ConcurrentHashMap<>();

    public RateLimitGlobalFilter(GatewayProperties properties,
                                 GatewayProblemWriter problemWriter,
                                 MeterRegistry meterRegistry) {
        this.properties = properties;
        this.problemWriter = problemWriter;
        this.meterRegistry = meterRegistry;
        int maxBuckets = Math.max(100, properties.getRateLimit().getMaxBuckets());
        this.buckets = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Bucket> eldest) {
                return size() > maxBuckets;
            }
        });
    }

    @Override
    public int getOrder() {
        return -1;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!properties.getRateLimit().isEnabled()) {
            return chain.filter(exchange);
        }

        ServerHttpRequest request = exchange.getRequest();
        String path = request.getURI().getRawPath();
        HttpMethod method = request.getMethod();

        // Never rate-limit JWKS discovery (services refresh keys dynamically)
        if (HttpMethod.GET.equals(method) && "/.well-known/jwks.json".equals(path)) {
            return chain.filter(exchange);
        }

        Rule rule = matchRule(method, path);
        if (rule.capacity() <= 0) {
            return chain.filter(exchange);
        }

        Mono<String> keyMono = rule.perIp()
                ? Mono.just(resolveClientIp(request))
                : resolveUserOrIp(exchange);

        return keyMono.flatMap(subject -> {
            String bucketKey = rule.name() + ":" + subject;
            Bucket bucket = buckets.computeIfAbsent(bucketKey, k -> newBucket(rule));
            ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);
            if (probe.isConsumed()) {
                return chain.filter(exchange);
            }

            long retryAfterSeconds = Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(probe.getNanosToWaitForRefill()));
            exchange.getResponse().getHeaders().set("Retry-After", String.valueOf(retryAfterSeconds));
            recordRateLimited(rule.name());
            return problemWriter.write(
                    exchange,
                    ErrorCode.RATE_LIMITED,
                    "Rate limit exceeded for rule '" + rule.name() + "'. Retry after " + retryAfterSeconds + "s."
            );
        });
    }

    private Rule matchRule(HttpMethod method, String path) {
        GatewayProperties.RateLimit rl = properties.getRateLimit();
        if (HttpMethod.POST.equals(method) && "/auth/login".equals(path)) {
            return new Rule("login", rl.getLoginPerMinute(), Duration.ofMinutes(1), true);
        }
        if (HttpMethod.POST.equals(method) && "/auth/register".equals(path)) {
            return new Rule("register", rl.getRegisterPerHour(), Duration.ofHours(1), true);
        }
        if (HttpMethod.POST.equals(method) && "/auth/forgot-password".equals(path)) {
            return new Rule("forgot-password", rl.getForgotPasswordPerHour(), Duration.ofHours(1), true);
        }
        if (HttpMethod.POST.equals(method) && "/customers/lookup".equals(path)) {
            return new Rule("lookup", rl.getLookupPerMinute(), Duration.ofMinutes(1), false);
        }
        if (HttpMethod.POST.equals(method) && "/payment-requests".equals(path)) {
            return new Rule("payment-requests", rl.getPaymentRequestsPerMinute(), Duration.ofMinutes(1), false);
        }
        return new Rule("default", rl.getDefaultPerMinute(), Duration.ofMinutes(1), false);
    }

    private Mono<String> resolveUserOrIp(ServerWebExchange exchange) {
        return exchange.getPrincipal()
                .map(RateLimitGlobalFilter::principalKey)
                .filter(k -> !k.isBlank())
                .defaultIfEmpty("ip:" + resolveClientIp(exchange.getRequest()));
    }

    private static String principalKey(Principal principal) {
        if (principal instanceof JwtAuthenticationToken jwtAuth && jwtAuth.getToken().getSubject() != null) {
            return "user:" + jwtAuth.getToken().getSubject();
        }
        return principal != null && principal.getName() != null ? "user:" + principal.getName() : "";
    }

    private String resolveClientIp(ServerHttpRequest request) {
        if (properties.isTrustProxyHeaders()) {
            String xff = request.getHeaders().getFirst("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                return xff.split(",")[0].trim();
            }
        }
        InetSocketAddress remote = request.getRemoteAddress();
        if (remote != null && remote.getAddress() != null) {
            return remote.getAddress().getHostAddress();
        }
        return "unknown";
    }

    private static Bucket newBucket(Rule rule) {
        Bandwidth limit = Bandwidth.builder()
                .capacity(rule.capacity())
                .refillGreedy(rule.capacity(), rule.window())
                .build();
        return Bucket.builder().addLimit(limit).build();
    }

    private void recordRateLimited(String ruleName) {
        counters.computeIfAbsent(ruleName, r -> Counter.builder(RATE_LIMITED_METRIC)
                        .description("Total requests rejected with HTTP 429 by rate-limit rule")
                        .tag("rule", r)
                        .register(meterRegistry))
                .increment();
    }
}
