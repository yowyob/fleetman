package com.yowyob.fleet.infrastructure.adapters.inbound.rest.integration;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** Renvoie l'en-tête X-Correlation-Id du client dans la réponse de l'API d'intégration. */
@Component
@Order(-200) // avant la sécurité (-100) : l'en-tête accompagne aussi les refus 401/403
public class IntegrationCorrelationWebFilter implements WebFilter {

    public static final String HEADER = "X-Correlation-Id";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (exchange.getRequest().getPath().value().startsWith("/api/integration/")) {
            String id = exchange.getRequest().getHeaders().getFirst(HEADER);
            if (id != null && !id.isBlank() && id.length() <= 100 && id.chars().allMatch(c -> c >= 0x20 && c < 0x7f)) {
                exchange.getResponse().getHeaders().set(HEADER, id);
            }
        }
        return chain.filter(exchange);
    }
}
