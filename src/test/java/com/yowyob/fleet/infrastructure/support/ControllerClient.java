package com.yowyob.fleet.infrastructure.support;

import com.yowyob.fleet.infrastructure.adapters.inbound.rest.GlobalExceptionHandler;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

/**
 * Builds a WebTestClient bound to a single controller (no Spring context), with the
 * GlobalExceptionHandler and an authenticated principal injected into the exchange.
 * Note: method security (@PreAuthorize) is not applied in this setup; role rules declared
 * with @PreAuthorize are covered by the e2e scripts. Only programmatic checks are tested here.
 */
public final class ControllerClient {

    private ControllerClient() {}

    public static WebTestClient bind(Object controller, Authentication auth) {
        return WebTestClient.bindToController(controller)
                .controllerAdvice(new GlobalExceptionHandler())
                .webFilter((exchange, chain) -> auth == null
                        ? chain.filter(exchange)
                        : chain.filter(exchange.mutate().principal(Mono.just(auth)).build()))
                .build();
    }
}
