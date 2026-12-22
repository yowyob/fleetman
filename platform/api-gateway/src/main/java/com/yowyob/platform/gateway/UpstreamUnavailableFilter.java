package com.yowyob.platform.gateway;

import java.net.ConnectException;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import reactor.core.publisher.Mono;

/**
 * Answers 503 Service Unavailable instead of 500 when the target instance refuses the
 * connection. This happens while a stopped instance is still listed in the Eureka registry
 * (until its lease expires) and with a static route whose target is down.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class UpstreamUnavailableFilter implements WebFilter {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        return chain.filter(exchange).onErrorMap(UpstreamUnavailableFilter::isConnectFailure,
                e -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Upstream service unavailable", e));
    }

    private static boolean isConnectFailure(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof ConnectException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
