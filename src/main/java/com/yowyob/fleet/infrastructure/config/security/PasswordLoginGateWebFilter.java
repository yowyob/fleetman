package com.yowyob.fleet.infrastructure.config.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.Set;

/**
 * Connexion par mot de passe (ancien parcours) derrière application.auth.password-login-enabled.
 * Désactivée, ses routes répondent 404 : seule la connexion Yowyob One ID reste ouverte.
 * Gardée active en dev et pour les scripts de test.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class PasswordLoginGateWebFilter implements WebFilter {

    static final Set<String> PASSWORD_ROUTES = Set.of(
            "/api/v1/auth/login",
            "/api/v1/auth/register",
            "/api/v1/auth/forgot-password",
            "/api/v1/auth/reset-password",
            "/api/v1/auth/discover-contexts",
            "/api/v1/auth/select-context");

    private final boolean passwordLoginEnabled;

    public PasswordLoginGateWebFilter(
            @Value("${application.auth.password-login-enabled:true}") boolean passwordLoginEnabled) {
        this.passwordLoginEnabled = passwordLoginEnabled;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (passwordLoginEnabled) return chain.filter(exchange);
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (path.endsWith("/") && path.length() > 1) path = path.substring(0, path.length() - 1);
        if (PASSWORD_ROUTES.contains(path)) {
            exchange.getResponse().setStatusCode(HttpStatus.NOT_FOUND);
            return exchange.getResponse().setComplete();
        }
        return chain.filter(exchange);
    }
}
