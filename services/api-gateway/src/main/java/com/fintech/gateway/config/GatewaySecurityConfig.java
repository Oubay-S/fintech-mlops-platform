package com.fintech.gateway.config;

import com.fintech.gateway.filter.GatewayProblemWriter;
import com.fintech.platform.error.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Reactive RS256 JWT resource server configuration for the API Gateway.
 * Validates tokens against auth-service's JWKS endpoint on every non-public route.
 */
@Configuration
@EnableWebFluxSecurity
public class GatewaySecurityConfig {

    @Bean
    @ConditionalOnMissingBean(ReactiveJwtDecoder.class)
    public ReactiveJwtDecoder reactiveJwtDecoder(
            @Value("${app.jwt.jwk-set-uri}") String jwkSetUri,
            @Value("${app.jwt.issuer:}") String issuer,
            @Value("${app.jwt.audience:}") String audience) {
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withJwkSetUri(jwkSetUri).build();
        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>();

        if (issuer != null && !issuer.isBlank()) {
            validators.add(JwtValidators.createDefaultWithIssuer(issuer));
        }
        if (audience != null && !audience.isBlank()) {
            validators.add(new JwtClaimValidator<List<String>>(
                    JwtClaimNames.AUD,
                    aud -> aud != null && aud.contains(audience)
            ));
        }
        if (!validators.isEmpty()) {
            decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(validators));
        }
        return decoder;
    }

    @Bean
    public SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http,
                                                         ReactiveJwtDecoder jwtDecoder,
                                                         GatewayProblemWriter problemWriter) {
        return http
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((exchange, e) ->
                                problemWriter.write(exchange, ErrorCode.UNAUTHENTICATED,
                                        "Missing or invalid Bearer JWT token"))
                        .accessDeniedHandler((exchange, e) ->
                                problemWriter.write(exchange, ErrorCode.FORBIDDEN,
                                        "Access denied for requested resource"))
                )
                .authorizeExchange(ex -> ex
                        // Public actuator endpoints (probes + Prometheus scrape)
                        .pathMatchers(HttpMethod.GET, "/actuator/health/**", "/actuator/prometheus").permitAll()
                        // Public JWKS discovery endpoint
                        .pathMatchers(HttpMethod.GET, "/.well-known/jwks.json").permitAll()
                        // Public auth endpoints (refresh authenticates via httpOnly cookie at auth-service)
                        .pathMatchers(HttpMethod.POST,
                                "/auth/register",
                                "/auth/login",
                                "/auth/refresh",
                                "/auth/forgot-password",
                                "/auth/reset-password").permitAll()
                        .pathMatchers(HttpMethod.GET, "/auth/verify").permitAll()
                        // Everything else requires a valid RS256 Bearer JWT
                        .anyExchange().authenticated()
                )
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt
                                .jwtDecoder(jwtDecoder)
                                .jwtAuthenticationConverter(jwtAuthenticationConverter())
                        )
                        .authenticationEntryPoint((exchange, e) ->
                                problemWriter.write(exchange, ErrorCode.UNAUTHENTICATED,
                                        "Missing or invalid Bearer JWT token"))
                        .accessDeniedHandler((exchange, e) ->
                                problemWriter.write(exchange, ErrorCode.FORBIDDEN,
                                        "Access denied for requested resource"))
                )
                .build();
    }

    private Converter<Jwt, Mono<AbstractAuthenticationToken>> jwtAuthenticationConverter() {
        return jwt -> Mono.just(new JwtAuthenticationToken(jwt, extractAuthorities(jwt), jwt.getSubject()));
    }

    private Collection<GrantedAuthority> extractAuthorities(Jwt jwt) {
        List<GrantedAuthority> authorities = new ArrayList<>();
        Object rolesClaim = jwt.getClaims().get("roles");
        if (rolesClaim instanceof Collection<?> roles) {
            for (Object role : roles) {
                if (role != null) {
                    addRole(authorities, role.toString());
                }
            }
        }
        Object singleRole = jwt.getClaims().get("role");
        if (singleRole != null) {
            addRole(authorities, singleRole.toString());
        }
        return authorities;
    }

    private static void addRole(List<GrantedAuthority> authorities, String role) {
        authorities.add(new SimpleGrantedAuthority(role.startsWith("ROLE_") ? role : "ROLE_" + role));
    }
}
