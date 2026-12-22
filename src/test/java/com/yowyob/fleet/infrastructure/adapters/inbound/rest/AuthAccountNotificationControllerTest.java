package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.PasswordResetService;
import com.yowyob.fleet.domain.model.Notification;
import com.yowyob.fleet.domain.ports.in.AuthUseCase;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.domain.ports.out.NotificationHistoryRepositoryPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.KernelAuthAdapter;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuthAccountNotificationControllerTest {

    private final UUID me = UUID.randomUUID();
    private final AuthUseCase auth = mock(AuthUseCase.class);
    private final AuthPort.UserDetail user = TestAuth.user(me, "FLEET_MANAGER");

    // ── AuthController ────────────────────────────────────────────────────

    private final PasswordResetService reset = mock(PasswordResetService.class);

    private WebTestClient authClient(AuthPort port) {
        return ControllerClient.bind(new AuthController(auth, port, reset), null);
    }

    @Test
    void loginAndRefresh_wrapTokensInApiResponse() {
        WebTestClient c = authClient(mock(AuthPort.class));
        when(auth.login("joe", "pw")).thenReturn(Mono.just(new AuthPort.AuthResponse("a", "r", user)));
        c.post().uri("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"identifier\":\"joe\",\"password\":\"pw\"}").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.data.accessToken").isEqualTo("a");

        when(auth.refreshToken("r")).thenReturn(Mono.empty());
        c.post().uri("/api/v1/auth/refresh").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"refreshToken\":\"r\"}").exchange().expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.code").isEqualTo("AUTH_005");
    }

    @Test
    void registerPasswordResetMeAndContexts() {
        WebTestClient c = authClient(mock(AuthPort.class));
        when(auth.register(any())).thenReturn(Mono.just(new AuthPort.AuthResponse("a", "r", user)));
        when(reset.forgotPassword("joe@x")).thenReturn(Mono.empty());
        when(reset.resetPassword("tok", "New1!")).thenReturn(Mono.empty());
        when(auth.me("Bearer t")).thenReturn(Mono.just(user));
        when(auth.selectContext(eq("sel"), eq("ctx"), any())).thenReturn(Mono.just(new AuthPort.AuthResponse("a", "r", user)));

        c.post().uri("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"username\":\"joe\",\"password\":\"pw\",\"email\":\"joe@x.cm\",\"phone\":\"+237\",\"roles\":[\"FLEET_MANAGER\"]}")
                .exchange().expectStatus().isOk();
        ArgumentCaptor<AuthUseCase.RegisterCommand> cmd = ArgumentCaptor.forClass(AuthUseCase.RegisterCommand.class);
        verify(auth).register(cmd.capture());
        assertEquals(List.of("FLEET_MANAGER"), cmd.getValue().roles());

        c.post().uri("/api/v1/auth/forgot-password").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"email\":\"joe@x\"}").exchange().expectStatus().isNoContent();
        c.post().uri("/api/v1/auth/reset-password").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"resetToken\":\"tok\",\"newPassword\":\"New1!\"}").exchange().expectStatus().isNoContent();
        c.get().uri("/api/v1/auth/me").header("Authorization", "Bearer t").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.id").isEqualTo(me.toString());
        c.post().uri("/api/v1/auth/select-context").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"selectionToken\":\"sel\",\"contextId\":\"ctx\"}").exchange().expectStatus().isOk();
    }

    @Test
    void discoverContexts_usesKernelInKernelModeAndAStubOtherwise() {
        authClient(mock(AuthPort.class)).post().uri("/api/v1/auth/discover-contexts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"principal\":\"joe\",\"password\":\"pw\"}").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.selectionToken").isEqualTo("fake-selection-token");

        KernelAuthAdapter kernel = mock(KernelAuthAdapter.class);
        when(kernel.discoverContexts("joe", "pw")).thenReturn(Mono.just(
                new AuthController.DiscoverContextsResponse("real", 60L, List.of())));
        authClient(kernel).post().uri("/api/v1/auth/discover-contexts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"principal\":\"joe\",\"password\":\"pw\"}").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.selectionToken").isEqualTo("real");
    }

    @Test
    void register_withInvalidEmailAndNoRoles_isRejected() {
        authClient(mock(AuthPort.class)).post().uri("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"username\":\"\",\"password\":\"\",\"email\":\"not-an-email\"}")
                .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(auth);
    }

    // ── AccountController ─────────────────────────────────────────────────

    private final WebTestClient account = ControllerClient.bind(new AccountController(auth), TestAuth.manager(me));

    @Test
    void account_profilePasswordPictureAndDeletion_actOnTokenOwner() {
        when(auth.me("Bearer t")).thenReturn(Mono.just(user));
        when(auth.updateProfile(eq(me), eq("Bearer t"), any())).thenReturn(Mono.just(user));
        when(auth.changePassword(me, "Bearer t", "old", "new")).thenReturn(Mono.empty());
        when(auth.updateProfilePicture(eq(me), eq("Bearer t"), any())).thenReturn(Mono.empty());
        when(auth.deleteAccount(me, "Bearer t")).thenReturn(Mono.empty());

        account.get().uri("/api/v1/account").header("Authorization", "Bearer t").exchange().expectStatus().isOk();
        account.put().uri("/api/v1/account").header("Authorization", "Bearer t").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"firstName\":\"Jo\"}").exchange().expectStatus().isOk();
        account.put().uri("/api/v1/account").header("Authorization", "Bearer t").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"email\":\"bad\"}").exchange().expectStatus().isBadRequest();
        account.put().uri("/api/v1/account/password").header("Authorization", "Bearer t").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"currentPassword\":\"old\",\"newPassword\":\"new\"}").exchange().expectStatus().isNoContent();
        account.put().uri("/api/v1/account/password").header("Authorization", "Bearer t").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"currentPassword\":\"\"}").exchange().expectStatus().isBadRequest();
        MultipartBodyBuilder b = new MultipartBodyBuilder();
        b.part("file", new ByteArrayResource(new byte[]{7}) {
            @Override
            public String getFilename() {
                return "me.png";
            }
        }).contentType(MediaType.IMAGE_PNG);
        account.post().uri("/api/v1/account/photo").header("Authorization", "Bearer t").contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(b.build())).exchange().expectStatus().isOk();
        account.delete().uri("/api/v1/account").header("Authorization", "Bearer t").exchange().expectStatus().isNoContent();

        ArgumentCaptor<AuthUseCase.UpdateProfileCommand> p = ArgumentCaptor.forClass(AuthUseCase.UpdateProfileCommand.class);
        verify(auth).updateProfile(eq(me), eq("Bearer t"), p.capture());
        assertEquals("Jo", p.getValue().firstName());
        ArgumentCaptor<AuthUseCase.FileContent> f = ArgumentCaptor.forClass(AuthUseCase.FileContent.class);
        verify(auth).updateProfilePicture(eq(me), eq("Bearer t"), f.capture());
        assertEquals("me.png", f.getValue().filename());
        verify(auth).deleteAccount(me, "Bearer t");
    }

    // ── NotificationController ────────────────────────────────────────────

    private final NotificationHistoryRepositoryPort history = mock(NotificationHistoryRepositoryPort.class);
    private final AccessScopeService scope = mock(AccessScopeService.class);
    private final WebTestClient notif = ControllerClient.bind(new NotificationController(history, scope), TestAuth.driver(me));

    @Test
    void notifications_areScopedToTheLocalUserAndPageSizeIsClamped() {
        UUID local = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        Notification n = new Notification(id, local, "Trip", "Assigned", "INFO", false, LocalDateTime.now(),
                "{\"type\":\"TRIP_ASSIGNED\",\"tripId\":\"t1\"}");
        Notification legacy = new Notification(UUID.randomUUID(), local, "Old", "x", "INFO", true, null, "not json");
        when(scope.resolveLocalUserId(me)).thenReturn(Mono.just(local));
        when(history.getUserNotifications(local, 0, 100)).thenReturn(Mono.just(
                new NotificationHistoryRepositoryPort.PagedResult<>(List.of(n, legacy), 2, 1, 0)));
        when(history.countUnread(local)).thenReturn(Mono.just(1L));
        when(history.markAsRead(id, local)).thenReturn(Mono.just(n));
        when(history.markAllAsRead(local)).thenReturn(Mono.just(2L));

        notif.get().uri("/api/v1/notifications?page=-3&size=5000").exchange().expectStatus().isOk()
                .expectBody()
                .jsonPath("$.unreadCount").isEqualTo(1)
                .jsonPath("$.content[0].event").isEqualTo("TRIP_ASSIGNED")
                .jsonPath("$.content[0].data.tripId").isEqualTo("t1")
                .jsonPath("$.content[1].data").isEmpty();
        notif.get().uri("/api/v1/notifications/unread-count").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.count").isEqualTo(1);
        notif.patch().uri("/api/v1/notifications/{id}/read", id).exchange().expectStatus().isOk();
        notif.patch().uri("/api/v1/notifications/read-all").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.updated").isEqualTo(2);
        verify(history).getUserNotifications(local, 0, 100);
    }
}
