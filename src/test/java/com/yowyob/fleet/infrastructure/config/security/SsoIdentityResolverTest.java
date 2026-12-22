package com.yowyob.fleet.infrastructure.config.security;

import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SsoIdentityResolverTest {

    static String jwt(String payloadJson) {
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        return enc.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + enc.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    @Test
    void readsOidcClaimsAndShortForms() {
        UUID sub = UUID.randomUUID();
        UUID org = UUID.randomUUID();
        UUID agency = UUID.randomUUID();
        UUID local = UUID.randomUUID();
        String token = jwt("{\"sub\":\"" + sub + "\",\"email\":\"a@b.cm\",\"preferredUsername\":\"ab\",\"organizationId\":\""
                + org + "\",\"aid\":\"" + agency + "\"}");
        var auth = new UsernamePasswordAuthenticationToken(TestAuth.user(local), "Bearer " + token, List.of());
        var id = SsoIdentityResolver.from(auth);
        assertEquals(local, id.principalId());
        assertEquals(sub, id.kernelUserId());
        assertEquals(org, id.organizationId());
        assertEquals(agency, id.agencyId());
        assertEquals("a@b.cm", id.email());
        assertEquals("ab", id.username());
        assertEquals(token, id.bearerToken());
    }

    @Test
    void opaqueTokenFallsBackToPrincipal() {
        UUID local = UUID.randomUUID();
        var id = SsoIdentityResolver.from(TestAuth.admin(local));
        assertEquals(local, id.principalId());
        assertEquals(local, id.kernelUserId());
        assertNull(id.organizationId());
        assertEquals("user@test.local", id.email());
        assertNull(SsoIdentityResolver.from(null));
    }

    @Test
    void currentBearerTokenReadsTheSecurityContext() {
        var auth = new UsernamePasswordAuthenticationToken("u", "Bearer abc", List.of());
        StepVerifier.create(SsoIdentityResolver.currentBearerToken()
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
                .expectNext("abc").verifyComplete();
        StepVerifier.create(SsoIdentityResolver.currentBearerToken()).verifyComplete();
    }
}
