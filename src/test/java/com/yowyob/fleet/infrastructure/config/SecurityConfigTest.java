package com.yowyob.fleet.infrastructure.config;

import tools.jackson.databind.ObjectMapper;
import com.yowyob.fleet.application.service.IdempotencyService;
import com.yowyob.fleet.domain.exception.AuthException;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.config.security.BearerTokenServerAuthenticationConverter;
import com.yowyob.fleet.infrastructure.config.security.IdempotencyWebFilter;
import com.yowyob.fleet.infrastructure.config.security.InternalSyncCallMarker;
import com.yowyob.fleet.infrastructure.config.security.JwtAuthenticationManager;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.WebFilterChainProxy;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.security.Principal;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Builds the real SecurityWebFilterChain (without a Spring context) and checks the access rules over HTTP. */
class SecurityConfigTest {

    @RestController
    static class ProbeController {
        @GetMapping({"/api/v1/vehicles", "/api/v1/health/ping", "/api/v1/auth/me", "/actuator/health"})
        Mono<String> probe(Principal principal) {
            return Mono.just(principal == null ? "anonymous" : "user");
        }

        @PostMapping("/api/v1/files/upload")
        Mono<String> upload() {
            return Mono.just("uploaded");
        }
    }

    private final AuthPort authPort = mock(AuthPort.class);
    private final UserLocalR2dbcRepository users = mock(UserLocalR2dbcRepository.class);
    private final IdempotencyService idempotency = mock(IdempotencyService.class);
    private final UUID userId = UUID.randomUUID();
    private final SecurityConfig config = new SecurityConfig(new JwtAuthenticationManager(authPort, users, passthroughRoles()),
            new BearerTokenServerAuthenticationConverter(),
            new IdempotencyWebFilter(idempotency, new ObjectMapper(), new InternalSyncCallMarker()));

    private WebTestClient client() {
        SecurityWebFilterChain chain = config.springSecurityFilterChain(ServerHttpSecurity.http());
        return WebTestClient.bindToController(new ProbeController())
                .webFilter(new WebFilterChainProxy(chain))
                .build();
    }

    @Test
    void publicRoutesAndPreflight_doNotRequireAToken() {
        WebTestClient c = client();
        c.get().uri("/api/v1/health/ping").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("anonymous");
        c.get().uri("/actuator/health").exchange().expectStatus().isOk();
        c.post().uri("/api/v1/files/upload").exchange().expectStatus().isOk();
        c.options().uri("http://localhost/api/v1/vehicles").header("Origin", "http://app.local")
                .header("Access-Control-Request-Method", "GET").exchange().expectStatus().isOk();
        verifyNoInteractions(authPort);
    }

    @Test
    void protectedRoute_withoutToken_is401() {
        client().get().uri("/api/v1/vehicles").exchange().expectStatus().isUnauthorized();
    }

    @Test
    void protectedRoute_withValidToken_isServed() {
        when(authPort.getUserProfile("good")).thenReturn(Mono.just(TestAuth.user(userId, "FLEET_MANAGER")));
        when(users.findById(userId)).thenReturn(Mono.empty());
        when(users.findByKernelId(userId)).thenReturn(Mono.empty());
        client().get().uri("/api/v1/vehicles").header("Authorization", "Bearer good")
                .exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("user");
    }

    @Test
    void invalidToken_isRejectedWithJsonBusinessCode() {
        when(authPort.getUserProfile(any())).thenReturn(Mono.error(AuthException.tokenExpired()));
        client().get().uri("/api/v1/vehicles").header("Authorization", "Bearer expired")
                .exchange().expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.code").isEqualTo("AUTH_005").jsonPath("$.status").isEqualTo(401);
    }

    @Test
    void lockedAccount_mapsToForbiddenWithCode() {
        when(authPort.getUserProfile(any())).thenReturn(Mono.error(AuthException.accountLocked()));
        client().get().uri("/api/v1/vehicles").header("Authorization", "Bearer locked")
                .exchange().expectStatus().isForbidden()
                .expectBody().jsonPath("$.code").isEqualTo("AUTH_002");
    }

    @Test
    void unexpectedAuthFailure_returns401WithEscapedMessage() {
        when(authPort.getUserProfile(any())).thenReturn(Mono.error(new IllegalStateException("bad \"sig\"")));
        client().get().uri("/api/v1/vehicles").header("Authorization", "Bearer x")
                .exchange().expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.code").isEqualTo("AUTH_001").jsonPath("$.detail").isEqualTo("bad \"sig\"");
    }

    @Test
    void staleTokenOnPublicAuthRoute_isStillRejected() {
        // The JWT filter matches every /api/v1/** path: a bad bearer header fails even on permitAll routes.
        when(authPort.getUserProfile(any())).thenReturn(Mono.error(AuthException.tokenExpired()));
        client().get().uri("/api/v1/auth/me").header("Authorization", "Bearer expired")
                .exchange().expectStatus().isUnauthorized();
    }

    @Test
    void cors_allowsAnyOriginWithCredentials() {
        var cors = config.corsConfigurationSource().getCorsConfiguration(
                org.springframework.mock.web.server.MockServerWebExchange.from(
                        org.springframework.mock.http.server.reactive.MockServerHttpRequest.get("/api/v1/x")));
        assertEquals(List.of("*"), cors.getAllowedOriginPatterns());
        assertTrue(cors.getAllowCredentials());
        assertTrue(cors.getAllowedMethods().contains("PATCH"));
    }

    private static com.yowyob.fleet.application.service.LocalRoleService passthroughRoles() {
        com.yowyob.fleet.application.service.LocalRoleService roles =
                org.mockito.Mockito.mock(com.yowyob.fleet.application.service.LocalRoleService.class);
        org.mockito.Mockito.when(roles.enrich(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        return roles;
    }
}
