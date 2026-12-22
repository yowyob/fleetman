package com.yowyob.fleet.infrastructure.config.security.integration;

import com.yowyob.fleet.application.service.integration.IntegrationClientService;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.IntegrationException;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.AuthenticationWebFilter;
import org.springframework.security.web.server.util.matcher.NegatedServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.web.cors.reactive.CorsConfigurationSource;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Sécurité de l'API d'intégration ({@code /api/integration/**}), distincte de celle des utilisateurs :
 * seuls les jetons d'application émis par FleetMan y sont acceptés, et ces jetons ne donnent accès à
 * aucune route {@code /api/v1/**}. Cette chaîne passe avant la chaîne principale.
 */
@Configuration
@RequiredArgsConstructor
public class IntegrationSecurityConfig {

    public static final String BASE = "/api/integration/v1";
    public static final String TOKEN_PATH = BASE + "/oauth/token";

    private final IntegrationTokenService tokens;
    private final IntegrationClientService clients;

    /** Jeton présenté, en attente de vérification. */
    static final class BearerToken extends AbstractAuthenticationToken {
        private final String token;

        BearerToken(String token) {
            super(List.of());
            this.token = token;
        }

        @Override public Object getCredentials() { return token; }
        @Override public Object getPrincipal() { return null; }
    }

    /** Application authentifiée : ses droits deviennent des autorités {@code SCOPE_<droit>}. */
    static final class ClientAuthentication extends AbstractAuthenticationToken {
        private final IntegrationPrincipal principal;

        ClientAuthentication(IntegrationPrincipal principal) {
            super(principal.scopes().stream().map(s -> new SimpleGrantedAuthority("SCOPE_" + s)).toList());
            this.principal = principal;
            setAuthenticated(true);
        }

        @Override public Object getCredentials() { return null; }
        @Override public Object getPrincipal() { return principal; }
        @Override public String getName() { return principal.clientId(); }
    }

    /** Erreur d'authentification portant l'exception métier (code INT_xxx). */
    static final class IntegrationAuthException extends AuthenticationException {
        private final transient DomainException domain;

        IntegrationAuthException(DomainException domain) {
            super(domain.getMessage());
            this.domain = domain;
        }
    }

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public SecurityWebFilterChain integrationSecurityFilterChain(ServerHttpSecurity http,
                                                                 CorsConfigurationSource corsConfigurationSource) {
        AuthenticationWebFilter filter = new AuthenticationWebFilter(authenticationManager());
        filter.setServerAuthenticationConverter(exchange -> {
            String header = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
            if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                return Mono.empty();
            }
            return Mono.just(new BearerToken(header.substring(7).trim()));
        });
        filter.setRequiresAuthenticationMatcher(new NegatedServerWebExchangeMatcher(
                ServerWebExchangeMatchers.pathMatchers(TOKEN_PATH)));
        filter.setAuthenticationFailureHandler((webExchange, e) -> writeProblem(webExchange.getExchange(),
                e instanceof IntegrationAuthException iae ? iae.domain : IntegrationException.invalidToken()));

        return http
                .securityMatcher(ServerWebExchangeMatchers.pathMatchers("/api/integration/**"))
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .requestCache(ServerHttpSecurity.RequestCacheSpec::disable)
                .exceptionHandling(h -> h
                        .authenticationEntryPoint((exchange, e) -> writeProblem(exchange, IntegrationException.invalidToken()))
                        .accessDeniedHandler((exchange, e) -> writeProblem(exchange,
                                IntegrationException.missingScope("requis par cette opération"))))
                .authorizeExchange(ex -> ex
                        .pathMatchers(HttpMethod.POST, TOKEN_PATH).permitAll()
                        .pathMatchers(HttpMethod.OPTIONS).permitAll()
                        .anyExchange().authenticated())
                .addFilterAt(filter, SecurityWebFiltersOrder.AUTHENTICATION)
                .build();
    }

    ReactiveAuthenticationManager authenticationManager() {
        return authentication -> Mono.defer(() -> {
                    IntegrationTokenService.Claims claims = tokens.verify((String) authentication.getCredentials());
                    return clients.loadActive(claims.clientUuid())
                            .onErrorMap(IntegrationException.class, e -> IntegrationException.clientRevoked())
                            .map(active -> {
                                // Droits du jeton, bornés par ceux que l'application détient encore.
                                Set<String> scopes = new LinkedHashSet<>(claims.scopes());
                                scopes.retainAll(active.scopes());
                                return (Authentication) new ClientAuthentication(new IntegrationPrincipal(active.id(),
                                        active.clientId(), active.name(), active.systemName(), Set.copyOf(scopes),
                                        active.companyIds()));
                            });
                })
                .onErrorMap(DomainException.class, IntegrationAuthException::new);
    }

    static Mono<Void> writeProblem(ServerWebExchange exchange, DomainException e) {
        var response = exchange.getResponse();
        if (response.isCommitted()) {
            return Mono.empty();
        }
        response.setStatusCode(e.getStatus());
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (e.getStatus() == HttpStatus.UNAUTHORIZED) {
            response.getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"fleetman-integration\"");
        }
        String detail = e.getMessage().replace("\\", "\\\\").replace("\"", "\\\"");
        String json = "{\"type\":\"about:blank\",\"title\":\"" + e.getStatus().getReasonPhrase() + "\",\"status\":"
                + e.getStatus().value() + ",\"code\":\"" + e.getBusinessCode() + "\",\"detail\":\"" + detail
                + "\",\"instance\":\"" + exchange.getRequest().getPath().value() + "\"}";
        DataBuffer buffer = response.bufferFactory().wrap(json.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }
}
