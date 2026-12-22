package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.PasswordResetService;
import com.yowyob.fleet.application.service.SsoService;
import com.yowyob.fleet.domain.exception.SsoException;
import com.yowyob.fleet.domain.ports.in.AuthUseCase;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.domain.ports.out.SsoKernelPort;
import com.yowyob.fleet.domain.ports.out.SsoPendingStorePort;
import com.yowyob.fleet.infrastructure.config.SsoProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SsoAuthControllerTest {

    private final Map<String, String> redis = new ConcurrentHashMap<>();
    private final List<Duration> ttls = new ArrayList<>();
    private final SsoPendingStorePort store = new SsoPendingStorePort() {
        @Override
        public Mono<Void> save(String state, String verifier, Duration ttl) {
            redis.put(state, verifier);
            ttls.add(ttl);
            return Mono.empty();
        }

        @Override
        public Mono<String> take(String state) {
            return Mono.justOrEmpty(redis.remove(state));
        }
    };

    private final SsoKernelPort kernel = mock(SsoKernelPort.class);
    private final AuthUseCase auth = mock(AuthUseCase.class);
    private final SsoProperties props = new SsoProperties();
    private final UUID me = UUID.randomUUID();
    private final AuthPort.UserDetail user = new AuthPort.UserDetail(me, "joe", "joe@x.cm", "+237600000000",
            "Joe", "Doe", "COMMERCIAL", List.of("FLEET_ADMIN"), List.of("fleet:read"),
            null, "ACME", null, null, true, null);
    private WebTestClient client;

    @BeforeEach
    void setUp() {
        props.setPortalUrl("https://auth.test");
        props.setRedirectUri("http://localhost:3100/auth/callback");
        props.setKernelBaseUrl("https://kernel.test");
        props.setFrontUrl("http://localhost:3100");
        client = clientWith(props, "secret");
    }

    private WebTestClient clientWith(SsoProperties p, String secret) {
        SsoService service = new SsoService(p, kernel, store, auth, "client-1", secret);
        return WebTestClient.bindToController(
                        new SsoAuthController(service, p, true),
                        new AuthController(auth, mock(AuthPort.class), mock(PasswordResetService.class)))
                .controllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private String start() {
        var result = client.get().uri("/api/v1/auth/sso/start").exchange()
                .expectStatus().isFound()
                .expectHeader().valueMatches(HttpHeaders.LOCATION, "^https://auth\\.test/authorize\\?.*")
                .expectHeader().valueMatches(HttpHeaders.CACHE_CONTROL, ".*no-store.*")
                .expectBody().returnResult();
        String setCookie = result.getResponseHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertNotNull(setCookie);
        assertTrue(setCookie.startsWith("fleetman-sso="), setCookie);
        assertTrue(setCookie.contains("HttpOnly"), setCookie);
        assertTrue(setCookie.contains("SameSite=Lax"), setCookie);
        assertTrue(setCookie.contains("Path=/"), setCookie);
        assertTrue(setCookie.contains("Max-Age=600"), setCookie);
        String state = setCookie.substring("fleetman-sso=".length(), setCookie.indexOf(';'));
        String location = result.getResponseHeaders().getFirst(HttpHeaders.LOCATION);
        assertTrue(location.contains("state=" + state), "cookie et state identiques");
        return state;
    }

    @Test
    void start_redirectsToPortal_setsCookie_andStoresPendingInRedis() {
        String state = start();
        assertTrue(redis.containsKey(state));
        assertEquals(List.of(Duration.ofMinutes(10)), ttls);
    }

    @Test
    void start_withoutConfiguration_redirectsToFrontLogin() {
        clientWith(props, "").get().uri("/api/v1/auth/sso/start?prompt=create").exchange()
                .expectStatus().isFound()
                .expectHeader().valueEquals(HttpHeaders.LOCATION, "http://localhost:3100/login?erreur=sso-indisponible")
                .expectHeader().doesNotExist(HttpHeaders.SET_COOKIE);
    }

    @Test
    void config_reportsModes() {
        client.get().uri("/api/v1/auth/sso/config").exchange().expectStatus().isOk()
                .expectBody()
                .jsonPath("$.ssoEnabled").isEqualTo(true)
                .jsonPath("$.passwordLoginEnabled").isEqualTo(true)
                .jsonPath("$.portalUrl").isEqualTo("https://auth.test");
    }

    @Test
    void exchange_success_returnsLoginBodyPlusContext_andClearsCookie() throws Exception {
        String state = start();
        when(kernel.exchangeCode(eq("c1"), eq("http://localhost:3100/auth/callback"), anyString())).thenReturn(Mono.just(
                new SsoKernelPort.SsoTokens("acc", 900, "ref", null, "t-1", "o-1", "a-1", me.toString())));
        when(auth.loginWithKernelTokens("acc", "ref")).thenReturn(Mono.just(new AuthPort.AuthResponse("acc", "ref", user)));
        when(auth.login("joe", "pw")).thenReturn(Mono.just(new AuthPort.AuthResponse("acc", "ref", user)));

        var sso = client.post().uri("/api/v1/auth/sso/exchange")
                .cookie("fleetman-sso", state)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("code", "c1", "state", state))
                .exchange().expectStatus().isOk()
                .expectHeader().valueMatches(HttpHeaders.SET_COOKIE, "^fleetman-sso=;.*Max-Age=0.*")
                .expectBody().returnResult().getResponseBody();
        var login = client.post().uri("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"identifier\":\"joe\",\"password\":\"pw\"}")
                .exchange().expectStatus().isOk()
                .expectBody().returnResult().getResponseBody();

        var mapper = JsonMapper.builderWithJackson2Defaults().build();
        JsonNode s = mapper.readTree(sso);
        JsonNode l = mapper.readTree(login);
        assertEquals(true, s.get("success").asBoolean());
        assertEquals(l.get("data").get("accessToken"), s.get("data").get("accessToken"));
        assertEquals(l.get("data").get("refreshToken"), s.get("data").get("refreshToken"));
        assertEquals(l.get("data").get("user"), s.get("data").get("user"), "même profil que /login");
        // Toutes les clés de /login sont présentes, plus le contexte.
        l.propertyNames().forEach(k -> assertTrue(s.has(k), k));
        l.get("data").propertyNames().forEach(k -> assertTrue(s.get("data").has(k), k));
        assertEquals("a-1", s.get("data").get("agencyId").asString());
        assertEquals("o-1", s.get("data").get("organizationId").asString());
        assertEquals("t-1", s.get("data").get("tenantId").asString());
        assertTrue(redis.isEmpty());
    }

    @Test
    void exchange_wrongState_isInvalidState() {
        String state = start();
        client.post().uri("/api/v1/auth/sso/exchange").cookie("fleetman-sso", state)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("code", "c1", "state", "forged"))
                .exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error").isEqualTo("invalid_state").jsonPath("$.message").exists();
        verify(kernel, never()).exchangeCode(any(), any(), any());
    }

    @Test
    void exchange_missingCookieOrPending_isLoginExpired() {
        String state = start();
        client.post().uri("/api/v1/auth/sso/exchange")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("code", "c1", "state", state))
                .exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error").isEqualTo("login_expired");
        redis.clear();
        client.post().uri("/api/v1/auth/sso/exchange").cookie("fleetman-sso", state)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("code", "c1", "state", state))
                .exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error").isEqualTo("login_expired");
    }

    @Test
    void exchange_codeReused_secondCallIsLoginExpired_andKernelInvalidGrantIsMapped() {
        String state = start();
        when(kernel.exchangeCode(eq("c1"), anyString(), anyString())).thenReturn(Mono.error(SsoException.invalidGrant()));
        client.post().uri("/api/v1/auth/sso/exchange").cookie("fleetman-sso", state)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("code", "c1", "state", state))
                .exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error").isEqualTo("invalid_grant");
        // Rejouer la même page de retour : l'entrée a déjà été consommée.
        client.post().uri("/api/v1/auth/sso/exchange").cookie("fleetman-sso", state)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("code", "c1", "state", state))
                .exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error").isEqualTo("login_expired");
    }

    @Test
    void exchange_invalidClient_isSsoError() {
        String state = start();
        when(kernel.exchangeCode(eq("c1"), anyString(), anyString()))
                .thenReturn(Mono.error(SsoException.ssoError(null, org.springframework.http.HttpStatus.BAD_REQUEST)));
        client.post().uri("/api/v1/auth/sso/exchange").cookie("fleetman-sso", state)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("code", "c1", "state", state))
                .exchange().expectStatus().isBadRequest()
                .expectBody().jsonPath("$.error").isEqualTo("sso_error");
    }

    @Test
    void logout_returnsPortalLogoutUrl() {
        when(kernel.logout("tok", "ref")).thenReturn(Mono.empty());
        client.post().uri("/api/v1/auth/sso/logout").header(HttpHeaders.AUTHORIZATION, "Bearer tok")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("refreshToken", "ref"))
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.logoutUrl")
                .isEqualTo("https://auth.test/logout?post_logout_redirect_uri=http%3A%2F%2Flocalhost%3A3100%2Flogin");
        verify(kernel).logout("tok", "ref");
    }

    @Test
    void contexts_relaysKernelData() {
        when(kernel.listContexts("tok")).thenReturn(Mono.just(Map.of(
                "application", Map.of("clientId", "client-1"),
                "contexts", List.of(Map.of("tenantId", "t", "eligible", true)))));
        client.get().uri("/api/v1/auth/contexts").header(HttpHeaders.AUTHORIZATION, "Bearer tok")
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.contexts[0].tenantId").isEqualTo("t")
                .jsonPath("$.application.clientId").isEqualTo("client-1");
    }

    private WebTestClient.ResponseSpec switchTo(UUID t, UUID o, UUID a) {
        var body = new java.util.HashMap<String, Object>();
        body.put("tenantId", t);
        body.put("organizationId", o);
        body.put("agencyId", a);
        return client.post().uri("/api/v1/auth/switch-context").header(HttpHeaders.AUTHORIZATION, "Bearer tok")
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange();
    }

    @Test
    void switchContext_200_202_403_404() {
        UUID t = UUID.randomUUID();
        UUID o = UUID.randomUUID();
        UUID a = UUID.randomUUID();

        when(kernel.switchContext("tok", t, o, null)).thenReturn(Mono.just(new SsoKernelPort.SwitchResult(false,
                new SsoKernelPort.SsoTokens("acc2", 900, "ref2", null, t.toString(), o.toString(), null, null))));
        when(auth.loginWithKernelTokens("acc2", "ref2")).thenReturn(Mono.just(new AuthPort.AuthResponse("acc2", "ref2", user)));
        switchTo(t, o, null).expectStatus().isOk().expectBody()
                .jsonPath("$.success").isEqualTo(true)
                .jsonPath("$.data.accessToken").isEqualTo("acc2")
                .jsonPath("$.data.user.id").isEqualTo(me.toString())
                .jsonPath("$.data.organizationId").isEqualTo(o.toString())
                .jsonPath("$.data.agencyId").isEmpty();

        when(kernel.switchContext("tok", t, o, a)).thenReturn(Mono.just(new SsoKernelPort.SwitchResult(true, null)));
        switchTo(t, o, a).expectStatus().isAccepted().expectBody()
                .jsonPath("$.mfaRequired").isEqualTo(true)
                .jsonPath("$.ssoUrl").isEqualTo("/api/v1/auth/sso/start?prompt=select_account&organization_id=" + o + "&agency_id=" + a);

        UUID other = UUID.randomUUID();
        when(kernel.switchContext("tok", t, other, null)).thenReturn(Mono.error(new SsoException(
                SsoException.CONTEXT_NOT_AVAILABLE, "Organisation non abonnée", org.springframework.http.HttpStatus.FORBIDDEN)));
        switchTo(t, other, null).expectStatus().isForbidden().expectBody()
                .jsonPath("$.errorCode").isEqualTo("CONTEXT_NOT_AVAILABLE")
                .jsonPath("$.message").isEqualTo("Organisation non abonnée");

        UUID otherAgency = UUID.randomUUID();
        when(kernel.switchContext("tok", t, o, otherAgency)).thenReturn(Mono.error(new SsoException(
                SsoException.AGENCY_NOT_AVAILABLE, "Agence refusée", org.springframework.http.HttpStatus.FORBIDDEN)));
        switchTo(t, o, otherAgency).expectStatus().isForbidden().expectBody()
                .jsonPath("$.errorCode").isEqualTo("AGENCY_NOT_AVAILABLE");

        UUID old = UUID.randomUUID();
        when(kernel.switchContext("tok", old, o, null)).thenReturn(Mono.error(SsoException.switchUnsupported()));
        switchTo(old, o, null).expectStatus().isNotFound().expectBody()
                .jsonPath("$.errorCode").isEqualTo("SWITCH_UNSUPPORTED");
    }
}
