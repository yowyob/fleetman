package com.yowyob.fleet.infrastructure.config.security;

import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityHelpersTest {

    private final BearerTokenServerAuthenticationConverter converter = new BearerTokenServerAuthenticationConverter();

    @Test
    void bearerHeader_isConvertedToTokenAuthentication() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/x").header("Authorization", "Bearer abc.def"));
        StepVerifier.create(converter.convert(exchange))
                .assertNext(a -> {
                    assertEquals("abc.def", a.getPrincipal());
                    assertEquals("abc.def", a.getCredentials());
                })
                .verifyComplete();
    }

    @Test
    void missingOrNonBearerHeader_yieldsEmpty() {
        StepVerifier.create(converter.convert(MockServerWebExchange.from(MockServerHttpRequest.get("/")))).verifyComplete();
        StepVerifier.create(converter.convert(MockServerWebExchange.from(
                MockServerHttpRequest.get("/").header("Authorization", "Basic dXNlcjpwYXNz")))).verifyComplete();
    }

    @Test
    void authPrincipal_detectsRoles() {
        UUID id = UUID.randomUUID();
        assertTrue(AuthPrincipal.isFleetAdmin(TestAuth.admin(id)));
        assertTrue(AuthPrincipal.isFleetAdmin(TestAuth.superAdmin(id)));
        assertTrue(AuthPrincipal.isFleetAdmin(TestAuth.auth(id, "ADMIN")));
        assertFalse(AuthPrincipal.isFleetAdmin(TestAuth.manager(id)));
        assertTrue(AuthPrincipal.isFleetManager(TestAuth.manager(id)));
        assertFalse(AuthPrincipal.isFleetManager(TestAuth.driver(id)));
        assertTrue(AuthPrincipal.isFleetDriver(TestAuth.driver(id)));
        assertEquals(id, AuthPrincipal.userId(TestAuth.driver(id)));
        // raw authority without ROLE_ prefix is also accepted
        var raw = new UsernamePasswordAuthenticationToken(TestAuth.user(id), "t", List.of(new SimpleGrantedAuthority("FLEET_DRIVER")));
        assertTrue(AuthPrincipal.isFleetDriver(raw));
    }

    @Test
    void internalSyncMarker_onlyMatchesItsOwnSecret() {
        InternalSyncCallMarker marker = new InternalSyncCallMarker();
        assertTrue(marker.matches(marker.value()));
        assertFalse(marker.matches(null));
        assertFalse(marker.matches("true"));
        assertNotEquals(marker.value(), new InternalSyncCallMarker().value());
    }
}
