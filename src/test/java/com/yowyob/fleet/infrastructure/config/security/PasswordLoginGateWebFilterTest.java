package com.yowyob.fleet.infrastructure.config.security;

import com.yowyob.fleet.domain.ports.out.AuthPort;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PasswordLoginGateWebFilterTest {

    private boolean passes(boolean enabled, MockServerHttpRequest request) {
        AtomicBoolean called = new AtomicBoolean();
        WebFilterChain chain = ex -> {
            called.set(true);
            return Mono.empty();
        };
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        new PasswordLoginGateWebFilter(enabled).filter(exchange, chain).block();
        if (!called.get()) assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode());
        return called.get();
    }

    @Test
    void flagOff_legacyPasswordRoutesAre404_ssoRoutesStayOpen() {
        for (String path : PasswordLoginGateWebFilter.PASSWORD_ROUTES) {
            assertFalse(passes(false, MockServerHttpRequest.post(path).build()), path);
            assertTrue(passes(true, MockServerHttpRequest.post(path).build()), path);
        }
        assertFalse(passes(false, MockServerHttpRequest.post("/api/v1/auth/login/").build()));
        assertTrue(passes(false, MockServerHttpRequest.get("/api/v1/auth/sso/start").build()));
        assertTrue(passes(false, MockServerHttpRequest.post("/api/v1/auth/sso/exchange").build()));
        assertTrue(passes(false, MockServerHttpRequest.post("/api/v1/auth/refresh").build()));
        assertTrue(passes(false, MockServerHttpRequest.get("/api/v1/auth/me").build()));
    }

    private static String jwt(String payload) {
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        return enc.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + enc.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    @Test
    void authPrincipal_exposesAgencyFromAgencyIdOrAidClaim() {
        UUID agency = UUID.randomUUID();
        UUID org = UUID.randomUUID();
        UUID tenant = UUID.randomUUID();
        AuthPort.UserDetail user = new AuthPort.UserDetail(UUID.randomUUID(), "u", null, null, null, null,
                null, List.of(), List.of(), null, null, null, null, true, null);

        var withAgencyId = new UsernamePasswordAuthenticationToken(user,
                jwt("{\"agencyId\":\"" + agency + "\",\"organizationId\":\"" + org + "\",\"tenantId\":\"" + tenant + "\"}"), List.of());
        assertEquals(agency, AuthPrincipal.agencyId(withAgencyId));
        assertEquals(org, AuthPrincipal.organizationId(withAgencyId));
        assertEquals(tenant, AuthPrincipal.tenantId(withAgencyId));

        var withAid = new UsernamePasswordAuthenticationToken(user,
                jwt("{\"aid\":\"" + agency + "\",\"oid\":\"" + org + "\",\"tid\":\"" + tenant + "\"}"), List.of());
        assertEquals(agency, AuthPrincipal.agencyId(withAid));
        assertEquals(org, AuthPrincipal.organizationId(withAid));
        assertEquals(tenant, AuthPrincipal.tenantId(withAid));

        var orgWide = new UsernamePasswordAuthenticationToken(user, jwt("{\"aid\":null,\"oid\":\"" + org + "\"}"), List.of());
        assertNull(AuthPrincipal.agencyId(orgWide));
        assertNull(AuthPrincipal.agencyId(new UsernamePasswordAuthenticationToken(user, "not-a-jwt", List.of())));
        assertEquals(agency, JwtClaims.agencyId("Bearer " + jwt("{\"aid\":\"" + agency + "\"}")));
    }
}
