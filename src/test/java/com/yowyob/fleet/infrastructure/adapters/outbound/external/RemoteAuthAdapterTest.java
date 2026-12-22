package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.exception.AuthException;
import com.yowyob.fleet.domain.ports.in.AuthUseCase;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.AuthApiClient;
import com.yowyob.fleet.infrastructure.support.StubExchange;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Legacy identity provider adapter (TraMaSys mode). */
class RemoteAuthAdapterTest {

    private final AuthApiClient api = mock(AuthApiClient.class);
    private final StubExchange http = new StubExchange();
    private final RemoteAuthAdapter adapter = new RemoteAuthAdapter(api, WebClient.builder().exchangeFunction(http));
    private final UUID userId = UUID.randomUUID();

    @BeforeEach
    void url() {
        ReflectionTestUtils.setField(adapter, "authServiceUrl", "http://auth.test");
    }

    private AuthApiClient.UserDetailResponse user() {
        return new AuthApiClient.UserDetailResponse(userId, "joe", "joe@x", "+237", "Joe", "Doe", "FLEET_MANAGEMENT",
                List.of("FLEET_MANAGER"), List.of("fleet:read"), "/p.png");
    }

    private static WebClientResponseException http(int status) {
        return WebClientResponseException.create(status, "status " + status, new HttpHeaders(),
                new byte[0], StandardCharsets.UTF_8);
    }

    private String userJson() {
        return "{\"id\":\"" + userId + "\",\"username\":\"joe\",\"roles\":[\"FLEET_MANAGER\"]}";
    }

    @Test
    void loginRefreshAndProfile_mapRemoteUser() {
        when(api.authenticate(any())).thenReturn(Mono.just(new AuthApiClient.TraMaSysResponse("a", "r", user())));
        when(api.refreshToken(any())).thenReturn(Mono.just(new AuthApiClient.TraMaSysResponse("a2", "r2", user())));
        when(api.getCurrentUser("Bearer t")).thenReturn(Mono.just(user()));
        when(api.getUserById(userId, "Bearer t")).thenReturn(Mono.just(user()));
        when(api.getAllUsers("Bearer t")).thenReturn(Flux.just(user()));
        when(api.getUsersByService("FLEET", "Bearer t")).thenReturn(Flux.error(new IllegalStateException()));
        when(api.deleteUser(userId, "Bearer t")).thenReturn(Mono.empty());

        StepVerifier.create(adapter.login("joe", "pw"))
                .assertNext(r -> {
                    assertEquals("a", r.accessToken());
                    assertEquals("/p.png", r.user().photoUrl());
                    assertEquals(List.of("FLEET_MANAGER"), r.user().roles());
                })
                .verifyComplete();
        StepVerifier.create(adapter.refresh("r")).assertNext(r -> assertEquals("r2", r.refreshToken())).verifyComplete();
        StepVerifier.create(adapter.getUserProfile("t")).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.getUserById(userId, "Bearer t")).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.getAllUsers("t")).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.getUsersByService("FLEET", "t")).verifyComplete();
        StepVerifier.create(adapter.deleteRemoteAccount(userId, "t")).verifyComplete();
        StepVerifier.create(adapter.roleExists("X")).expectNext(true).verifyComplete();
        StepVerifier.create(adapter.createRole("X")).verifyComplete();
    }

    private void assertLoginCode(int status, String code) {
        when(api.authenticate(any())).thenReturn(Mono.error(http(status)));
        StepVerifier.create(adapter.login("joe", "pw"))
                .expectErrorSatisfies(e -> assertEquals(code, ((AuthException) e).getBusinessCode())).verify();
    }

    @Test
    void remoteHttpErrors_mapToBusinessCodes() {
        assertLoginCode(401, "AUTH_005");
        assertLoginCode(409, "AUTH_004");
        assertLoginCode(403, "AUTH_002");
        assertLoginCode(404, "AUTH_404");
        assertLoginCode(502, "AUTH_GENERIC");
        when(api.authenticate(any())).thenReturn(Mono.error(new IllegalStateException("boom")));
        StepVerifier.create(adapter.login("joe", "pw")).expectError(IllegalStateException.class).verify();
        when(api.getAllUsers(anyString())).thenReturn(Flux.error(http(401)));
        StepVerifier.create(adapter.getAllUsers("t")).expectError(AuthException.class).verify();
    }

    @Test
    void webClientOperations_targetIdentityServiceUrls() {
        http.on("PUT /api/users/" + userId + "/password", HttpStatus.OK, null)
            .on("PUT /api/users/" + userId, HttpStatus.OK, userJson())
            .on("PATCH /api/users/" + userId, HttpStatus.OK, "{}")
            .on("POST /api/users/" + userId + "/picture", HttpStatus.OK, "{}")
            .on("POST /api/auth/register", HttpStatus.OK, "{\"accessToken\":\"a\",\"refreshToken\":\"r\",\"user\":" + userJson() + "}");

        StepVerifier.create(adapter.updateUserProfile(userId, "t", new AuthUseCase.UpdateProfileCommand("J", "D", null, null)))
                .assertNext(u -> assertEquals("joe", u.username())).verifyComplete();
        assertEquals("Bearer t", http.last().headers().getFirst("Authorization"));
        StepVerifier.create(adapter.changePassword(userId, "t", "old", "new")).verifyComplete();
        StepVerifier.create(adapter.moveUserToService(userId, "OTHER", "t")).verifyComplete();
        StepVerifier.create(adapter.updateProfilePicture(userId, "t",
                new AuthUseCase.FileContent("p.png", "image/png", new byte[]{1}))).verifyComplete();
        StepVerifier.create(adapter.registerInRemote(new AuthUseCase.RegisterCommand("joe", "pw", "joe@x", null, "J", "D",
                        List.of("FLEET_MANAGER"), null)))
                .assertNext(r -> assertEquals(userId, r.user().id())).verifyComplete();
        assertTrue(http.requests.stream().allMatch(r -> r.url().getHost().equals("auth.test")));
    }

    @Test
    void webClientErrors_areMappedOrSwallowedForServiceMove() {
        StubExchange failing = new StubExchange()
                .on("PUT /api/users/", HttpStatus.CONFLICT, "{}")
                .on("PATCH /api/users/", HttpStatus.INTERNAL_SERVER_ERROR, "{}")
                .on("POST /api/users/", HttpStatus.INTERNAL_SERVER_ERROR, "{}");
        RemoteAuthAdapter a = new RemoteAuthAdapter(api, WebClient.builder().exchangeFunction(failing));
        ReflectionTestUtils.setField(a, "authServiceUrl", "http://auth.test");
        StepVerifier.create(a.updateUserProfile(userId, null, new AuthUseCase.UpdateProfileCommand(null, null, null, null)))
                .expectErrorSatisfies(e -> assertEquals("AUTH_004", ((AuthException) e).getBusinessCode())).verify();
        StepVerifier.create(a.moveUserToService(userId, "OTHER", "t")).verifyComplete();
        StepVerifier.create(a.updateProfilePicture(userId, "t", new AuthUseCase.FileContent("p.png", "image/png", new byte[]{1})))
                .expectError(WebClientResponseException.class).verify();
    }
}
