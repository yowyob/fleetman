package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.exception.AuthException;
import com.yowyob.fleet.domain.exception.SsoException;
import com.yowyob.fleet.infrastructure.support.StubExchange;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.HttpMessageWriter;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.reactive.function.BodyInserter;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KernelSsoAdapterTest {

    private final StubExchange stub = new StubExchange();
    private final KernelSsoAdapter adapter = new KernelSsoAdapter(
            WebClient.builder().baseUrl("http://kernel.test").exchangeFunction(stub).build(),
            WebClient.builder().baseUrl("http://kernel.test/kernel-api").exchangeFunction(stub).build(),
            "client-1", "se+cr/et=");

    static String body(ClientRequest request) {
        MockClientHttpRequest mock = new MockClientHttpRequest(request.method(), request.url());
        request.body().insert(mock, new BodyInserter.Context() {
            @Override
            public List<HttpMessageWriter<?>> messageWriters() {
                return ExchangeStrategies.withDefaults().messageWriters();
            }

            @Override
            public Optional<org.springframework.http.server.reactive.ServerHttpRequest> serverRequest() {
                return Optional.empty();
            }

            @Override
            public Map<String, Object> hints() {
                return Map.of();
            }
        }).block();
        return mock.getBodyAsString().block();
    }

    @Test
    void exchangeCode_postsFormAtKernelRoot_andMapsTokens() {
        stub.on("POST /oauth2/token", HttpStatus.OK, """
                {"access_token":"acc","token_type":"Bearer","expires_in":900,"refresh_token":"ref",
                 "refresh_expires_in":1209600,"scope":"openid","tenant_id":"t","organization_id":"o",
                 "agency_id":"a","user_id":"u"}""");

        StepVerifier.create(adapter.exchangeCode("c1", "http://localhost:3100/auth/callback", "ver"))
                .assertNext(t -> {
                    assertEquals("acc", t.accessToken());
                    assertEquals(900, t.expiresIn());
                    assertEquals("ref", t.refreshToken());
                    assertEquals(1209600L, t.refreshExpiresIn());
                    assertEquals("t", t.tenantId());
                    assertEquals("o", t.organizationId());
                    assertEquals("a", t.agencyId());
                    assertEquals("u", t.userId());
                })
                .verifyComplete();

        ClientRequest request = stub.last();
        assertEquals("/oauth2/token", request.url().getPath(), "racine du noyau, pas /kernel-api");
        assertTrue(request.headers().getContentType().toString().startsWith("application/x-www-form-urlencoded"));
        assertFalse(request.headers().containsHeader("Authorization"), "client_secret_post, pas de Basic");
        String form = body(request);
        assertTrue(form.contains("grant_type=authorization_code"), form);
        assertTrue(form.contains("client_id=client-1"), form);
        assertTrue(form.contains("client_secret=se%2Bcr%2Fet%3D"), form);
        assertTrue(form.contains("code=c1"), form);
        assertTrue(form.contains("redirect_uri=http%3A%2F%2Flocalhost%3A3100%2Fauth%2Fcallback"), form);
        assertTrue(form.contains("code_verifier=ver"), form);
    }

    @Test
    void exchangeCode_mapsInvalidGrantAndInvalidClient() {
        stub.on("POST /oauth2/token", HttpStatus.BAD_REQUEST, "{\"error\":\"invalid_grant\"}");
        StepVerifier.create(adapter.exchangeCode("c1", "r", "v"))
                .expectErrorMatches(e -> e instanceof SsoException s && "invalid_grant".equals(s.code())
                        && s.getStatus() == HttpStatus.BAD_REQUEST)
                .verify();

        StubExchange other = new StubExchange().on("POST /oauth2/token", HttpStatus.UNAUTHORIZED, "{\"error\":\"invalid_client\"}");
        KernelSsoAdapter bad = new KernelSsoAdapter(other.webClient(), other.webClient(), "c", "s");
        StepVerifier.create(bad.exchangeCode("c1", "r", "v"))
                .expectErrorMatches(e -> e instanceof SsoException s && "sso_error".equals(s.code()))
                .verify();
    }

    @Test
    void exchangeCode_unreachableKernel_isUnavailable() {
        WebClient down = WebClient.builder().baseUrl("http://kernel.test")
                .exchangeFunction(r -> Mono.error(new java.net.ConnectException("refused"))).build();
        StepVerifier.create(new KernelSsoAdapter(down, down, "c", "s").exchangeCode("c1", "r", "v"))
                .expectErrorMatches(e -> e instanceof SsoException s && s.getStatus() == HttpStatus.SERVICE_UNAVAILABLE)
                .verify();
    }

    @Test
    void listContexts_sendsUserAndClientHeaders_andRelaysData() {
        stub.on("GET /kernel-api/api/auth/me/contexts", HttpStatus.OK,
                "{\"success\":true,\"data\":{\"application\":{\"clientId\":\"client-1\"},\"current\":null,\"contexts\":[{\"tenantId\":\"t\",\"eligible\":true}]}}");
        Map<String, Object> data = adapter.listContexts("tok").block();
        assertTrue(data.containsKey("application"));
        assertTrue(data.containsKey("current"));
        assertEquals(1, ((List<?>) data.get("contexts")).size());

        ClientRequest request = stub.last();
        assertEquals("Bearer tok", request.headers().getFirst("Authorization"));
        assertEquals("client-1", request.headers().getFirst("X-Client-Id"));
        assertEquals("se+cr/et=", request.headers().getFirst("X-Api-Key"));
        assertNull(request.headers().getFirst("X-Tenant-Id"), "le contexte est celui du jeton");
    }

    @Test
    void switchContext_okMfaAndErrors() {
        UUID t = UUID.randomUUID();
        UUID o = UUID.randomUUID();
        stub.on("POST /kernel-api/api/auth/switch-context", HttpStatus.OK, """
                {"success":true,"data":{"nextStep":"DONE","selectedTenantId":"%s","selectedOrganizationId":"%s",
                 "selectedAgencyId":null,"session":{"accessToken":"acc2","expiresInSeconds":900,"refreshToken":"ref2"}}}"""
                .formatted(t, o));
        StepVerifier.create(adapter.switchContext("tok", t, o, null))
                .assertNext(r -> {
                    assertFalse(r.mfaRequired());
                    assertEquals("acc2", r.tokens().accessToken());
                    assertEquals("ref2", r.tokens().refreshToken());
                    assertEquals(o.toString(), r.tokens().organizationId());
                    assertNull(r.tokens().agencyId());
                })
                .verifyComplete();
        String sent = body(stub.last());
        assertTrue(sent.contains("\"tenantId\":\"" + t + "\""), sent);
        assertTrue(sent.contains("\"agencyId\":null"), sent);

        assertEquals(true, switchWith(HttpStatus.OK, "{\"data\":{\"nextStep\":\"CONFIRM_MFA\",\"mfaToken\":\"m\"}}")
                .block().mfaRequired());

        StepVerifier.create(switchWith(HttpStatus.FORBIDDEN, "{\"errorCode\":\"AUTH_AGENCY_NOT_AVAILABLE\",\"message\":\"Agence refusée\"}"))
                .expectErrorMatches(e -> e instanceof SsoException s && "AGENCY_NOT_AVAILABLE".equals(s.code())
                        && "Agence refusée".equals(s.getMessage()))
                .verify();
        StepVerifier.create(switchWith(HttpStatus.FORBIDDEN, "{\"errorCode\":\"CONTEXT_NOT_AVAILABLE\"}"))
                .expectErrorMatches(e -> e instanceof SsoException s && "CONTEXT_NOT_AVAILABLE".equals(s.code()))
                .verify();
        StepVerifier.create(switchWith(HttpStatus.NOT_FOUND, ""))
                .expectErrorMatches(e -> e instanceof SsoException s && "SWITCH_UNSUPPORTED".equals(s.code())
                        && s.getStatus() == HttpStatus.NOT_FOUND)
                .verify();
        StepVerifier.create(switchWith(HttpStatus.UNAUTHORIZED, "{}"))
                .expectError(AuthException.class)
                .verify();
    }

    private Mono<com.yowyob.fleet.domain.ports.out.SsoKernelPort.SwitchResult> switchWith(HttpStatus status, String json) {
        StubExchange s = new StubExchange().on("POST /api/auth/switch-context", status, json);
        return new KernelSsoAdapter(s.webClient(), s.webClient(), "c", "k")
                .switchContext("tok", UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    }

    @Test
    void logout_postsRefreshTokenWithBearer() {
        stub.on("POST /kernel-api/api/auth/logout", HttpStatus.OK, "{}");
        adapter.logout("tok", "ref").block();
        assertEquals("Bearer tok", stub.last().headers().getFirst("Authorization"));
        assertTrue(body(stub.last()).contains("\"refreshToken\":\"ref\""));
    }
}
