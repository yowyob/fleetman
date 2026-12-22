package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.SsoException;
import com.yowyob.fleet.domain.ports.in.AuthUseCase;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.domain.ports.out.SsoKernelPort;
import com.yowyob.fleet.domain.ports.out.SsoPendingStorePort;
import com.yowyob.fleet.infrastructure.config.SsoProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SsoServiceTest {

    /** Store en mémoire qui retient aussi la durée demandée. */
    static final class MemoryStore implements SsoPendingStorePort {
        final Map<String, String> entries = new ConcurrentHashMap<>();
        Duration lastTtl;

        @Override
        public Mono<Void> save(String state, String verifier, Duration ttl) {
            entries.put(state, verifier);
            lastTtl = ttl;
            return Mono.empty();
        }

        @Override
        public Mono<String> take(String state) {
            return Mono.justOrEmpty(entries.remove(state));
        }
    }

    private final SsoKernelPort kernel = mock(SsoKernelPort.class);
    private final AuthUseCase auth = mock(AuthUseCase.class);
    private final MemoryStore store = new MemoryStore();
    private final SsoProperties props = new SsoProperties();
    private SsoService service;

    private final UUID userId = UUID.randomUUID();
    private final AuthPort.UserDetail user = new AuthPort.UserDetail(userId, "joe", "joe@x.cm", null,
            null, null, "COMMERCIAL", List.of("FLEET_ADMIN"), List.of(), null, null, null, null, true, null);

    @BeforeEach
    void setUp() {
        props.setPortalUrl("https://auth.test/");
        props.setRedirectUri("http://localhost:3100/auth/callback");
        props.setKernelBaseUrl("https://kernel.test");
        props.setFrontUrl("http://localhost:3100");
        service = new SsoService(props, kernel, store, auth, "client-1", "secret-1");
    }

    static Map<String, String> query(String url) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String pair : URI.create(url).getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            out.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        return out;
    }

    @Test
    void start_buildsAuthorizeUrlWithPkceAndStoresVerifier() {
        UUID org = UUID.randomUUID();
        var result = service.start("create", org.toString(), "not-a-uuid").block();

        assertTrue(result.redirectUrl().startsWith("https://auth.test/authorize?"));
        Map<String, String> q = query(result.redirectUrl());
        assertEquals("code", q.get("response_type"));
        assertEquals("client-1", q.get("client_id"));
        assertEquals("http://localhost:3100/auth/callback", q.get("redirect_uri"));
        assertEquals("S256", q.get("code_challenge_method"));
        assertEquals("openid", q.get("scope"));
        assertEquals("create", q.get("prompt"));
        assertEquals(org.toString(), q.get("organization_id"));
        assertFalse(q.containsKey("agency_id"), "UUID invalide ignoré");
        assertEquals(result.state(), q.get("state"));
        assertEquals(24, Base64.getUrlDecoder().decode(result.state()).length);

        String verifier = store.entries.get(result.state());
        assertEquals(43, verifier.length());
        String expected = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(SsoService.sha256(verifier.getBytes(StandardCharsets.US_ASCII)));
        assertEquals(expected, q.get("code_challenge"));
        assertEquals(Duration.ofMinutes(10), store.lastTtl);
        assertFalse(result.redirectUrl().contains("secret-1"));
        assertFalse(result.redirectUrl().contains(verifier));
    }

    @Test
    void start_rejectsUnknownPromptAndMalformedIds() {
        var q = query(service.start("none", "1-1-1-1-1", "x").block().redirectUrl());
        assertFalse(q.containsKey("prompt"));
        assertFalse(q.containsKey("organization_id"));
        assertEquals("select_account", query(service.start("select_account", null, null).block().redirectUrl()).get("prompt"));
        assertEquals("login", query(service.start("login", null, null).block().redirectUrl()).get("prompt"));
    }

    @Test
    void start_withoutConfiguration_redirectsToFrontLoginError() {
        SsoService unconfigured = new SsoService(props, kernel, store, auth, "client-1", "");
        var result = unconfigured.start(null, null, null).block();
        assertEquals("http://localhost:3100/login?erreur=sso-indisponible", result.redirectUrl());
        assertNull(result.state());
        assertTrue(store.entries.isEmpty());

        props.setEnabled(false);
        assertFalse(service.isConfigured());
    }

    private String startAndGetState() {
        return service.start(null, null, null).block().state();
    }

    @Test
    void exchange_success_opensSessionWithAgency() {
        String state = startAndGetState();
        String verifier = store.entries.get(state);
        when(kernel.exchangeCode("code-1", "http://localhost:3100/auth/callback", verifier)).thenReturn(Mono.just(
                new SsoKernelPort.SsoTokens("acc", 900, "ref", 1209600L, "t-1", "o-1", "a-1", userId.toString())));
        when(auth.loginWithKernelTokens("acc", "ref")).thenReturn(Mono.just(new AuthPort.AuthResponse("acc", "ref", user)));

        StepVerifier.create(service.exchange("code-1", state, state))
                .assertNext(s -> {
                    assertEquals("acc", s.auth().accessToken());
                    assertEquals("ref", s.auth().refreshToken());
                    assertEquals(userId, s.auth().user().id());
                    assertEquals("t-1", s.tenantId());
                    assertEquals("o-1", s.organizationId());
                    assertEquals("a-1", s.agencyId());
                })
                .verifyComplete();
        assertTrue(store.entries.isEmpty(), "entrée consommée");
    }

    @Test
    void exchange_wrongState_isRejectedAndBurnsThePendingLogin() {
        String state = startAndGetState();

        StepVerifier.create(service.exchange("code-1", state + "x", state))
                .expectErrorMatches(e -> e instanceof SsoException s && SsoException.INVALID_STATE.equals(s.code()))
                .verify();
        // Usage unique : même avec le bon state, le parcours est à recommencer.
        StepVerifier.create(service.exchange("code-1", state, state))
                .expectErrorMatches(e -> e instanceof SsoException s && SsoException.LOGIN_EXPIRED.equals(s.code()))
                .verify();
        verify(kernel, never()).exchangeCode(anyString(), anyString(), anyString());
    }

    @Test
    void exchange_missingCookieOrPending_isLoginExpired() {
        String state = startAndGetState();
        StepVerifier.create(service.exchange("code-1", state, null))
                .expectErrorMatches(e -> e instanceof SsoException s && SsoException.LOGIN_EXPIRED.equals(s.code()))
                .verify();
        StepVerifier.create(service.exchange("code-1", "other", "other"))
                .expectErrorMatches(e -> e instanceof SsoException s && SsoException.LOGIN_EXPIRED.equals(s.code()))
                .verify();
        StepVerifier.create(service.exchange(null, state, state))
                .expectErrorMatches(e -> e instanceof SsoException s && SsoException.INVALID_STATE.equals(s.code()))
                .verify();
    }

    @Test
    void exchange_codeReused_isInvalidGrant() {
        String state = startAndGetState();
        when(kernel.exchangeCode(eq("used"), anyString(), anyString())).thenReturn(Mono.error(SsoException.invalidGrant()));
        StepVerifier.create(service.exchange("used", state, state))
                .expectErrorMatches(e -> e instanceof SsoException s && SsoException.INVALID_GRANT.equals(s.code()))
                .verify();
        verify(auth, never()).loginWithKernelTokens(any(), any());
    }

    @Test
    void exchange_notConfigured_isUnavailable() {
        SsoService unconfigured = new SsoService(props, kernel, store, auth, "", "secret");
        StepVerifier.create(unconfigured.exchange("c", "s", "s"))
                .expectErrorMatches(e -> e instanceof SsoException s && s.getStatus().value() == 503)
                .verify();
    }

    @Test
    void logout_revokesBestEffortAndReturnsPortalLogoutUrl() {
        when(kernel.logout("acc", "ref")).thenReturn(Mono.error(new RuntimeException("down")));
        StepVerifier.create(service.logout("acc", "ref"))
                .expectNext("https://auth.test/logout?post_logout_redirect_uri=http%3A%2F%2Flocalhost%3A3100%2Flogin")
                .verifyComplete();
        verify(kernel).logout("acc", "ref");
    }

    @Test
    void switchContext_mfaGivesSelectAccountUrl_otherwiseNewSession() {
        UUID t = UUID.randomUUID();
        UUID o = UUID.randomUUID();
        UUID a = UUID.randomUUID();
        when(kernel.switchContext("acc", t, o, a)).thenReturn(Mono.just(new SsoKernelPort.SwitchResult(true, null)));
        StepVerifier.create(service.switchContext("acc", t, o, a))
                .assertNext(r -> {
                    assertTrue(r.mfaRequired());
                    assertEquals("/api/v1/auth/sso/start?prompt=select_account&organization_id=" + o + "&agency_id=" + a, r.ssoUrl());
                })
                .verifyComplete();

        when(kernel.switchContext("acc", t, o, null)).thenReturn(Mono.just(new SsoKernelPort.SwitchResult(false,
                new SsoKernelPort.SsoTokens("acc2", 900, "ref2", null, t.toString(), o.toString(), null, null))));
        when(auth.loginWithKernelTokens("acc2", "ref2")).thenReturn(Mono.just(new AuthPort.AuthResponse("acc2", "ref2", user)));
        StepVerifier.create(service.switchContext("acc", t, o, null))
                .assertNext(r -> {
                    assertFalse(r.mfaRequired());
                    assertEquals("acc2", r.session().auth().accessToken());
                    assertEquals(o.toString(), r.session().organizationId());
                    assertNull(r.session().agencyId());
                })
                .verifyComplete();

        StepVerifier.create(service.switchContext("acc", null, o, null))
                .expectError(SsoException.class).verify();
    }

    @Test
    void constantTimeEquals_comparesWholeValue() {
        assertTrue(SsoService.constantTimeEquals("abc", "abc"));
        assertFalse(SsoService.constantTimeEquals("abc", "abd"));
        assertFalse(SsoService.constantTimeEquals("abc", "abcd"));
    }
}
