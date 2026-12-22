package com.yowyob.fleet.infrastructure.config.security;

import com.yowyob.fleet.application.service.PlanLimitGuard;
import com.yowyob.fleet.domain.exception.SubscriptionException;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Exercises the reactive filter() path of PlanAccessWebFilter (subscription enforcement). */
class PlanAccessWebFilterChainTest {

    private final PlanLimitGuard guard = mock(PlanLimitGuard.class);
    private final PlanAccessWebFilter filter = new PlanAccessWebFilter(guard);
    private final AtomicBoolean chainCalled = new AtomicBoolean();
    private final WebFilterChain chain = ex -> {
        chainCalled.set(true);
        return Mono.empty();
    };

    private Mono<Void> run(MockServerWebExchange exchange, Authentication auth) {
        Mono<Void> m = filter.filter(exchange, chain);
        return auth == null ? m : m.contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth));
    }

    @Test
    void nonApiAndAlwaysAllowedRoutes_bypassTheGuard() {
        StepVerifier.create(run(MockServerWebExchange.from(MockServerHttpRequest.get("/actuator/health")), null)).verifyComplete();
        StepVerifier.create(run(MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/auth/login")),
                TestAuth.manager(UUID.randomUUID()))).verifyComplete();
        assertTrue(chainCalled.get());
        verifyNoInteractions(guard);
    }

    @Test
    void companyManager_withValidSubscription_passesWithRequiredFeature() {
        UUID id = UUID.randomUUID();
        when(guard.assertAccess(id, "KPI_REPORTS")).thenReturn(Mono.empty());
        StepVerifier.create(run(MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/kpis/fleet/1")),
                TestAuth.manager(id))).verifyComplete();
        assertTrue(chainCalled.get());
        verify(guard).assertAccess(id, "KPI_REPORTS");
    }

    @Test
    void companyAdmin_onCoreRoute_isCheckedWithoutFeature() {
        UUID id = UUID.randomUUID();
        when(guard.assertAccess(id, null)).thenReturn(Mono.empty());
        StepVerifier.create(run(MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/vehicles")),
                TestAuth.admin(id))).verifyComplete();
        assertTrue(chainCalled.get());
    }

    @Test
    void expiredSubscription_isRejectedWithJsonProblemAndChainNotCalled() {
        UUID id = UUID.randomUUID();
        SubscriptionException ex = SubscriptionException.expired();
        when(guard.assertAccess(any(), any())).thenReturn(Mono.error(ex));
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/trips"));
        StepVerifier.create(run(exchange, TestAuth.manager(id))).verifyComplete();
        assertFalse(chainCalled.get());
        assertEquals(ex.getStatus(), exchange.getResponse().getStatusCode());
        String body = exchange.getResponse().getBodyAsString().block();
        assertTrue(body.contains("\"code\":\"" + ex.getBusinessCode() + "\""));
        assertTrue(body.contains("\"status\":" + ex.getStatus().value()));
    }

    @Test
    void driversSuperAdminsAndAnonymous_areNotSubjectToPlan() {
        StepVerifier.create(run(MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/trips")),
                TestAuth.driver(UUID.randomUUID()))).verifyComplete();
        StepVerifier.create(run(MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/trips")),
                TestAuth.auth(UUID.randomUUID(), "FLEET_ADMIN", "FLEET_SUPER_ADMIN"))).verifyComplete();
        StepVerifier.create(run(MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/trips")), null)).verifyComplete();
        assertTrue(chainCalled.get());
        verifyNoInteractions(guard);
    }
}
