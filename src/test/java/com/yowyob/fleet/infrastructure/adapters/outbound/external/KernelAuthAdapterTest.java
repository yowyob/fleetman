package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.exception.AuthException;
import com.yowyob.fleet.domain.ports.in.AuthUseCase;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAdminApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.ApiResponse;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.DiscoverContextsResponse;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.DiscoveredContext;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.LoginResponse;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.OrganizationRef;
import com.yowyob.fleet.infrastructure.config.KernelTokenHolder;
import com.yowyob.fleet.infrastructure.config.security.KernelJwtVerifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.ConnectException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KernelAuthAdapterTest {

    private final KernelAuthApiClient client = mock(KernelAuthApiClient.class);
    private final KernelAdminApiClient admin = mock(KernelAdminApiClient.class);
    private final KernelTokenHolder tokenHolder = mock(KernelTokenHolder.class);
    private final KernelJwtVerifier verifier = mock(KernelJwtVerifier.class);
    private KernelAuthAdapter adapter;

    private final UUID userId = UUID.randomUUID();
    private final UUID orgFleet = UUID.randomUUID();
    private final UUID orgOther = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        adapter = new KernelAuthAdapter(client, admin, tokenHolder, null, verifier);
        ReflectionTestUtils.setField(adapter, "serviceName", "FLEET_MANAGEMENT");
        ReflectionTestUtils.setField(adapter, "defaultOrgId", "");
        ReflectionTestUtils.setField(adapter, "defaultTenantId", "tenant");
    }

    private static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(true, data, "ok", null, null);
    }

    private static <T> ApiResponse<T> ko(String msg) {
        return new ApiResponse<>(false, null, msg, "ERR", null);
    }

    private static String jwt(String payloadJson) {
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        return enc.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + enc.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    private static WebClientResponseException http(int status, String body) {
        return WebClientResponseException.create(status, "x", new HttpHeaders(),
                body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    private LoginResponse session(List<String> authorities, String refresh) {
        return new LoginResponse(userId, UUID.randomUUID(), null, "joe", "joe@x", "+237", "access", "sess",
                refresh, "Bearer", 900L, authorities, null);
    }

    // ── login ──────────────────────────────────────────────────────────────

    @Test
    void login_prefersOrganizationProvidingTheFleetService() {
        var ctx = new DiscoveredContext("ctx-1", null, userId, null, List.of(
                new OrganizationRef(orgOther, "other", "BILLING", null),
                new OrganizationRef(orgFleet, "fleet", null, List.of("fleet_management"))));
        when(client.discoverContexts(any())).thenReturn(Mono.just(ok(new DiscoverContextsResponse("sel", 60L, List.of(ctx)))));
        when(client.selectContext(any())).thenReturn(Mono.just(ok(new KernelAuthApiClient.ContextualLoginResponse(null, orgFleet,
                session(List.of("ROLE_FLEET_MANAGER", "FLEET_DRIVER#org", "fleet:read"), "rt_1")))));

        StepVerifier.create(adapter.login("joe", "pw"))
                .assertNext(r -> {
                    assertEquals("access", r.accessToken());
                    assertEquals("rt_1", r.refreshToken());
                    assertEquals(List.of("FLEET_MANAGER", "FLEET_DRIVER"), r.user().roles());
                    assertEquals("FLEET_MANAGEMENT", r.user().service());
                })
                .verifyComplete();

        ArgumentCaptor<KernelAuthApiClient.SelectContextRequest> captor = ArgumentCaptor.forClass(KernelAuthApiClient.SelectContextRequest.class);
        verify(client).selectContext(captor.capture());
        assertEquals(orgFleet, captor.getValue().organizationId());
        assertEquals("sel", captor.getValue().selectionToken());
    }

    @Test
    void login_fallsBackToFirstOrganizationThenToContextWithoutOrganization() {
        var withOrgs = new DiscoveredContext("ctx-a", null, userId, null, List.of(new OrganizationRef(orgOther, "o", "X", null)));
        when(client.discoverContexts(any())).thenReturn(Mono.just(ok(new DiscoverContextsResponse("sel", 60L, List.of(withOrgs)))));
        when(client.selectContext(any())).thenReturn(Mono.just(ok(new KernelAuthApiClient.ContextualLoginResponse(null, null, session(null, null)))));
        StepVerifier.create(adapter.login("joe", "pw"))
                .assertNext(r -> {
                    assertEquals("", r.refreshToken());
                    assertEquals(List.of(), r.user().roles());
                })
                .verifyComplete();

        var noOrg = new DiscoveredContext("ctx-b", null, userId, null, null);
        when(client.discoverContexts(any())).thenReturn(Mono.just(ok(new DiscoverContextsResponse("sel", 60L, List.of(noOrg)))));
        StepVerifier.create(adapter.login("joe", "pw")).expectNextCount(1).verifyComplete();
        ArgumentCaptor<KernelAuthApiClient.SelectContextRequest> captor = ArgumentCaptor.forClass(KernelAuthApiClient.SelectContextRequest.class);
        verify(client, org.mockito.Mockito.times(2)).selectContext(captor.capture());
        assertEquals(orgOther, captor.getAllValues().get(0).organizationId());
        assertNull(captor.getAllValues().get(1).organizationId());
    }

    @Test
    void login_rejectsUnsuccessfulOrEmptyDiscovery() {
        when(client.discoverContexts(any())).thenReturn(Mono.just(ko("bad")));
        StepVerifier.create(adapter.login("joe", "pw"))
                .expectErrorSatisfies(e -> assertEquals("AUTH_001", ((AuthException) e).getBusinessCode())).verify();

        when(client.discoverContexts(any())).thenReturn(Mono.just(ok(new DiscoverContextsResponse("sel", 60L, List.of()))));
        StepVerifier.create(adapter.login("joe", "pw")).expectError(AuthException.class).verify();

        when(client.discoverContexts(any())).thenReturn(Mono.just(ok(new DiscoverContextsResponse("sel", 60L,
                List.of(new DiscoveredContext(" ", null, null, null, null))))));
        StepVerifier.create(adapter.login("joe", "pw")).expectError(AuthException.class).verify();
        verify(client, never()).selectContext(any());
    }

    @Test
    void login_rejectsFailedContextSelection() {
        var ctx = new DiscoveredContext("ctx", null, userId, null, null);
        when(client.discoverContexts(any())).thenReturn(Mono.just(ok(new DiscoverContextsResponse("sel", 60L, List.of(ctx)))));
        when(client.selectContext(any())).thenReturn(Mono.just(ko("nope")));
        StepVerifier.create(adapter.login("joe", "pw")).expectError(AuthException.class).verify();
    }

    private void assertLoginErrorCode(Throwable kernelError, String expectedCode) {
        when(client.discoverContexts(any())).thenReturn(Mono.error(kernelError));
        StepVerifier.create(adapter.login("joe", "pw"))
                .expectErrorSatisfies(e -> assertEquals(expectedCode, ((AuthException) e).getBusinessCode()))
                .verify();
    }

    @Test
    void login_mapsKernelHttpErrorsToBusinessCodes() {
        assertLoginErrorCode(http(401, "{}"), "AUTH_001");
        assertLoginErrorCode(http(401, "{\"code\":\"AUTH_INVALID_REFRESH_TOKEN\"}"), "AUTH_005");
        assertLoginErrorCode(http(403, ""), "AUTH_002");
        assertLoginErrorCode(http(404, ""), "AUTH_GENERIC");
        assertLoginErrorCode(http(409, ""), "AUTH_004");
        assertLoginErrorCode(http(500, "boom"), "AUTH_GENERIC");
    }

    @Test
    void login_yowyobIdentityError_carriesKernelMessage() {
        when(client.discoverContexts(any())).thenReturn(Mono.error(
                http(401, "{\"code\":\"AUTH_YOWYOB_IDENTITY\",\"message\":\"Use your Yowyob id\"}")));
        StepVerifier.create(adapter.login("joe", "pw"))
                .expectErrorSatisfies(e -> {
                    assertEquals("AUTH_008", ((AuthException) e).getBusinessCode());
                    assertEquals("Use your Yowyob id", e.getMessage());
                })
                .verify();
    }

    @Test
    void login_connectivityFailures_mapToServiceUnavailable() {
        assertLoginErrorCode(new WebClientRequestException(new ConnectException("refused"), HttpMethod.POST,
                URI.create("http://kernel"), new HttpHeaders()), "AUTH_006");
        assertLoginErrorCode(new RuntimeException(new java.util.concurrent.TimeoutException()), "AUTH_006");

        IllegalStateException other = new IllegalStateException("bug");
        when(client.discoverContexts(any())).thenReturn(Mono.error(other));
        StepVerifier.create(adapter.login("joe", "pw")).expectErrorMatches(e -> e == other).verify();
    }

    // ── refresh / profile ─────────────────────────────────────────────────

    @Test
    void refresh_parsesNewAccessTokenAndKeepsOldRefreshWhenNoneReturned() {
        String access = jwt("{\"sub\":\"" + userId + "\",\"permissions\":[\"ROLE_FLEET_ADMIN\",\"x:y\"]}");
        when(client.refreshToken(any())).thenReturn(Mono.just(ok(new KernelAuthApiClient.RefreshTokenResponse(access, " ", "Bearer", 900L))));
        StepVerifier.create(adapter.refresh("rt_old"))
                .assertNext(r -> {
                    assertEquals(access, r.accessToken());
                    assertEquals("rt_old", r.refreshToken());
                    assertEquals(userId, r.user().id());
                    assertEquals(List.of("FLEET_ADMIN"), r.user().roles());
                    assertEquals(List.of("ROLE_FLEET_ADMIN", "x:y"), r.user().permissions());
                })
                .verifyComplete();
    }

    @Test
    void refresh_failureMapsToTokenExpired() {
        when(client.refreshToken(any())).thenReturn(Mono.just(ko("expired")));
        StepVerifier.create(adapter.refresh("rt"))
                .expectErrorSatisfies(e -> assertEquals("AUTH_005", ((AuthException) e).getBusinessCode())).verify();
        when(client.refreshToken(any())).thenReturn(Mono.error(http(401, "AUTH_INVALID_REFRESH_TOKEN")));
        StepVerifier.create(adapter.refresh("rt"))
                .expectErrorSatisfies(e -> assertEquals("AUTH_005", ((AuthException) e).getBusinessCode())).verify();
    }

    @Test
    void getUserProfile_verifiesSignatureThenParsesClaims() {
        String token = jwt("{\"sub\":\"" + userId + "\",\"exp\":" + (Instant.now().getEpochSecond() + 600) + ",\"permissions\":[\"FLEET_DRIVER\"]}");
        when(verifier.verify(token)).thenReturn(Mono.empty());
        StepVerifier.create(adapter.getUserProfile("Bearer " + token))
                .assertNext(u -> {
                    assertEquals(userId, u.id());
                    assertEquals(List.of("FLEET_DRIVER"), u.roles());
                })
                .verifyComplete();
        verify(verifier).verify(token);
    }

    @Test
    void getUserProfile_rejectsBadSignatureExpiredMalformedOrNonUuidSubject() {
        String expired = jwt("{\"sub\":\"" + userId + "\",\"exp\":1}");
        String noUuid = jwt("{\"sub\":\"bob\"}");
        String noPermissions = jwt("{\"sub\":\"" + userId + "\",\"permissions\":\"bad\"}");
        when(verifier.verify(anyString())).thenReturn(Mono.empty());
        when(verifier.verify("forged")).thenReturn(Mono.error(AuthException.invalidCredentials()));

        StepVerifier.create(adapter.getUserProfile("forged")).expectError(AuthException.class).verify();
        StepVerifier.create(adapter.getUserProfile(expired))
                .expectErrorSatisfies(e -> assertEquals("AUTH_005", ((AuthException) e).getBusinessCode())).verify();
        StepVerifier.create(adapter.getUserProfile(noUuid)).expectError(AuthException.class).verify();
        StepVerifier.create(adapter.getUserProfile("onlyonepart")).expectError(AuthException.class).verify();
        StepVerifier.create(adapter.getUserProfile("a.%%%.c")).expectError(AuthException.class).verify();
        StepVerifier.create(adapter.getUserProfile(noPermissions))
                .assertNext(u -> assertEquals(List.of(), u.roles())).verifyComplete();
    }

    @Test
    void getUserById_onlyReturnsTheTokenOwner() {
        String token = jwt("{\"sub\":\"" + userId + "\"}");
        when(verifier.verify(token)).thenReturn(Mono.empty());
        StepVerifier.create(adapter.getUserById(userId, token)).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.getUserById(UUID.randomUUID(), token)).verifyComplete();
        StepVerifier.create(adapter.updateUserProfile(userId, token, null)).expectNextCount(1).verifyComplete();
    }

    // ── register / admin listing / context flow ───────────────────────────

    @Test
    void registerInRemote_usesOwnerTokenAndMapsCreatedUser() {
        when(tokenHolder.getValidAccessToken()).thenReturn(Mono.just("owner"));
        when(admin.registerUser(eq("Bearer owner"), eq("tenant"), eq(""), any())).thenReturn(Mono.just(ok(
                new KernelAuthApiClient.UserAccountResponse(userId, null, null, "joe", "joe@x", "+237", "ACTIVE", null, null))));
        var cmd = new AuthUseCase.RegisterCommand("joe", "pw", "joe@x", "+237", "Joe", "Doe", List.of("FLEET_DRIVER"), null);
        StepVerifier.create(adapter.registerInRemote(cmd))
                .assertNext(r -> {
                    assertEquals(userId, r.user().id());
                    assertEquals("Joe", r.user().firstName());
                    assertEquals(List.of("FLEET_DRIVER"), r.user().roles());
                })
                .verifyComplete();

        when(admin.registerUser(anyString(), any(), any(), any())).thenReturn(Mono.just(ko("exists")));
        StepVerifier.create(adapter.registerInRemote(cmd))
                .expectErrorSatisfies(e -> assertEquals("exists", e.getMessage())).verify();

        when(admin.registerUser(anyString(), any(), any(), any())).thenReturn(Mono.error(http(409, "")));
        StepVerifier.create(adapter.registerInRemote(cmd))
                .expectErrorSatisfies(e -> assertEquals("AUTH_004", ((AuthException) e).getBusinessCode())).verify();
    }

    @Test
    void getUsersByService_mapsAdminsAndSwallowsErrors() {
        when(client.listAdmins("Bearer t")).thenReturn(Mono.just(ok(List.of(
                new KernelAuthApiClient.UserAccountResponse(userId, null, null, "a", "a@x", null, "ACTIVE", null, List.of("ROLE_FLEET_ADMIN")),
                new KernelAuthApiClient.UserAccountResponse(UUID.randomUUID(), null, null, "b", "b@x", null, "LOCKED", null, null)))));
        StepVerifier.create(adapter.getAllUsers("t"))
                .assertNext(u -> {
                    assertTrue(u.isActive());
                    assertEquals(List.of("FLEET_ADMIN"), u.roles());
                })
                .assertNext(u -> assertTrue(!u.isActive()))
                .verifyComplete();

        when(client.listAdmins(anyString())).thenReturn(Mono.just(ko("no")));
        StepVerifier.create(adapter.getUsersByService("X", "Bearer t")).verifyComplete();
        when(client.listAdmins(anyString())).thenReturn(Mono.error(http(500, "")));
        StepVerifier.create(adapter.getUsersByService("X", null)).verifyComplete();
    }

    @Test
    void discoverAndSelectContext_exposeContextsAndSession() {
        var ctx = new DiscoveredContext("ctx", UUID.randomUUID(), userId, null,
                List.of(new OrganizationRef(orgFleet, "fleet", "OTHER", List.of("FLEET_MANAGEMENT"))));
        when(client.discoverContexts(any())).thenReturn(Mono.just(ok(new DiscoverContextsResponse("sel", 30L,
                List.of(ctx, new DiscoveredContext("ctx2", null, null, null, null))))));
        StepVerifier.create(adapter.discoverContexts("joe", "pw"))
                .assertNext(r -> {
                    assertEquals("sel", r.selectionToken());
                    assertEquals(2, r.contexts().size());
                    assertEquals("FLEET_MANAGEMENT", r.contexts().get(0).organizations().get(0).service());
                    assertEquals(List.of(), r.contexts().get(1).organizations());
                })
                .verifyComplete();

        when(client.discoverContexts(any())).thenReturn(Mono.just(ko("bad")));
        StepVerifier.create(adapter.discoverContexts("joe", "pw")).expectError(AuthException.class).verify();
        when(client.discoverContexts(any())).thenReturn(Mono.error(http(401, "")));
        StepVerifier.create(adapter.discoverContexts("joe", "pw")).expectError(AuthException.class).verify();

        when(client.selectContext(any())).thenReturn(Mono.just(ok(new KernelAuthApiClient.ContextualLoginResponse(null, orgFleet, session(List.of(), "rt")))));
        StepVerifier.create(adapter.selectContext("sel", "ctx", orgFleet))
                .assertNext(r -> assertEquals("rt", r.refreshToken())).verifyComplete();
        when(client.selectContext(any())).thenReturn(Mono.just(ok(new KernelAuthApiClient.ContextualLoginResponse(null, orgFleet, null))));
        StepVerifier.create(adapter.selectContext("sel", "ctx", orgFleet)).expectError(AuthException.class).verify();
        when(client.selectContext(any())).thenReturn(Mono.error(http(403, "")));
        StepVerifier.create(adapter.selectContext("sel", "ctx", orgFleet)).expectError(AuthException.class).verify();
    }

    // ── password flows ─────────────────────────────────────────────────────

    private void stubSuccessfulLogin() {
        var ctx = new DiscoveredContext("ctx", null, userId, null, null);
        when(client.discoverContexts(any())).thenReturn(Mono.just(ok(new DiscoverContextsResponse("sel", 60L, List.of(ctx)))));
        when(client.selectContext(any())).thenReturn(Mono.just(ok(new KernelAuthApiClient.ContextualLoginResponse(null, null, session(List.of(), "rt")))));
    }

    @Test
    void changePassword_verifiesCurrentPasswordBeforeChangingIt() {
        when(client.getMe("Bearer t")).thenReturn(Mono.just(ok(
                new KernelAuthApiClient.UserAccountResponse(userId, null, null, "joe", "joe@x", null, "ACTIVE", null, null))));
        stubSuccessfulLogin();
        when(client.changePassword(eq("Bearer t"), any())).thenReturn(Mono.empty());
        StepVerifier.create(adapter.changePassword(userId, "t", "old", "new")).verifyComplete();
        verify(client).changePassword(eq("Bearer t"), eq(new KernelAuthApiClient.ChangePasswordRequest("old", "new")));
    }

    @Test
    void changePassword_wrongCurrentPassword_isRejected422WithoutChange() {
        when(client.getMe(anyString())).thenReturn(Mono.just(ok(
                new KernelAuthApiClient.UserAccountResponse(userId, null, null, "joe", "joe@x", null, "ACTIVE", null, null))));
        when(client.discoverContexts(any())).thenReturn(Mono.error(http(401, "")));
        StepVerifier.create(adapter.changePassword(userId, "Bearer t", "bad", "new"))
                .expectErrorSatisfies(e -> assertEquals(422, ((AuthException) e).getStatus().value())).verify();
        verify(client, never()).changePassword(anyString(), any());

        when(client.getMe(anyString())).thenReturn(Mono.just(ko("no")));
        StepVerifier.create(adapter.changePassword(userId, "t", "bad", "new")).expectError(AuthException.class).verify();
    }

    @Test
    void changePassword_kernelEndpointFailure_mapsTo503() {
        when(client.getMe(anyString())).thenReturn(Mono.just(ok(
                new KernelAuthApiClient.UserAccountResponse(userId, null, null, "joe", "joe@x", null, "ACTIVE", null, null))));
        stubSuccessfulLogin();
        when(client.changePassword(anyString(), any())).thenReturn(Mono.error(http(404, "")));
        StepVerifier.create(adapter.changePassword(userId, "t", "old", "new"))
                .expectErrorSatisfies(e -> assertEquals(503, ((AuthException) e).getStatus().value())).verify();
    }

    @Test
    void forgotAndResetPassword_delegateToKernel() {
        when(client.forgotPassword(any())).thenReturn(Mono.empty());
        when(client.resetPassword(any())).thenReturn(Mono.error(http(400, "")));
        StepVerifier.create(adapter.forgotPassword("joe@x")).verifyComplete();
        StepVerifier.create(adapter.resetPassword("tok", "pw")).expectError(WebClientResponseException.class).verify();
        verify(client).forgotPassword(new KernelAuthApiClient.ForgotPasswordRequest("joe@x"));
    }

    @Test
    void unsupportedOperations_areNoOps() {
        StepVerifier.create(adapter.deleteRemoteAccount(userId, "t")).verifyComplete();
        StepVerifier.create(adapter.moveUserToService(userId, "X", "t")).verifyComplete();
        StepVerifier.create(adapter.updateProfilePicture(userId, "t", null)).verifyComplete();
        StepVerifier.create(adapter.roleExists("R")).expectNext(true).verifyComplete();
        StepVerifier.create(adapter.createRole("R")).verifyComplete();
    }
}
