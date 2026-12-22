package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.DriverRegistrationService;
import com.yowyob.fleet.application.service.ManagerInvitationService;
import com.yowyob.fleet.application.service.OnboardingService;
import com.yowyob.fleet.domain.exception.OnboardingException;
import com.yowyob.fleet.domain.model.FleetRole;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** WebTestClient over the onboarding and manager invitation endpoints (services mocked, no network). */
class OnboardingControllerTest {

    private final OnboardingService onboarding = mock(OnboardingService.class);
    private final DriverRegistrationService drivers = mock(DriverRegistrationService.class);
    private final ManagerInvitationService invitations = mock(ManagerInvitationService.class);
    private final UUID me = UUID.randomUUID();
    private final UUID org = UUID.randomUUID();

    @Test
    void status_returnsTheContractShape() {
        when(onboarding.status(any(), any())).thenReturn(Mono.just(
                new OnboardingService.Status(OnboardingService.State.NEEDS_COMPANY, org, "Acme", null, null, null)));
        ControllerClient.bind(new OnboardingController(onboarding, drivers), TestAuth.auth(me))
                .get().uri("/api/v1/onboarding/status").exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.state").isEqualTo("NEEDS_COMPANY")
                .jsonPath("$.organizationId").isEqualTo(org.toString())
                .jsonPath("$.organizationName").isEqualTo("Acme");
        verify(onboarding).status(argThat(w -> me.equals(w.principalId())), eq(java.util.Set.of()));
    }

    @Test
    void status_passesTokenRoles() {
        when(onboarding.status(any(), any())).thenReturn(Mono.just(
                new OnboardingService.Status(OnboardingService.State.READY, null, null, "FLEET_ADMIN", null, null)));
        ControllerClient.bind(new OnboardingController(onboarding, drivers), TestAuth.admin(me))
                .get().uri("/api/v1/onboarding/status").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.role").isEqualTo("FLEET_ADMIN");
        verify(onboarding).status(any(), eq(java.util.Set.of(FleetRole.FLEET_ADMIN)));
    }

    @Test
    void company_acceptsTheWebOnboardingBody() {
        when(onboarding.activateCompany(any(), any())).thenReturn(Mono.just(
                new OnboardingService.Status(OnboardingService.State.PENDING_APPROVAL, org, "Acme", "FLEET_ADMIN", null, me)));
        Map<String, Object> body = Map.of("companyName", "Acme", "phone", "+237699000000",
                "requestedBillingCycle", "MONTHLY",
                "documents", List.of(Map.of("docType", "ID_CARD", "docNumber", "1", "fileUrl", "/api/v1/files/a.png",
                        "fileMimeType", "image/png", "fileOriginalName", "a.png", "issuer", "DGSN")));
        ControllerClient.bind(new OnboardingController(onboarding, drivers), TestAuth.auth(me))
                .post().uri("/api/v1/onboarding/company").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange()
                .expectStatus().isCreated()
                .expectBody().jsonPath("$.state").isEqualTo("PENDING_APPROVAL");
        verify(onboarding).activateCompany(any(), argThat(c -> "Acme".equals(c.companyName())
                && c.documents().size() == 1 && "ID_CARD".equals(c.documents().get(0).docType())
                && c.requestedBillingCycle() == com.yowyob.fleet.domain.model.BillingCycle.MONTHLY));
    }

    @Test
    void company_mapsDomainErrors() {
        when(onboarding.activateCompany(any(), any())).thenReturn(Mono.error(OnboardingException.organizationTaken()));
        ControllerClient.bind(new OnboardingController(onboarding, drivers), TestAuth.auth(me))
                .post().uri("/api/v1/onboarding/company").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("companyName", "Acme")).exchange()
                .expectStatus().isEqualTo(409);
    }

    @Test
    void driverRequest_delegatesWithTheIdentity() {
        when(drivers.submitAsOneIdUser(any(), any())).thenReturn(Mono.just(
                new DriverRegistrationService.Submitted(UUID.randomUUID(), "North", "PENDING")));
        ControllerClient.bind(new OnboardingController(onboarding, drivers), TestAuth.auth(me))
                .post().uri("/api/v1/onboarding/driver-request").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("fleetCode", "ABC123", "firstName", "Jean", "lastName", "Doe", "licenceNumber", "LT1"))
                .exchange()
                .expectStatus().isCreated()
                .expectBody().jsonPath("$.fleetName").isEqualTo("North");
        verify(drivers).submitAsOneIdUser(argThat(w -> me.equals(w.principalId())), argThat(r -> "ABC123".equals(r.fleetCode())));
    }

    @Test
    void managerInvitations_inviteListCancel() {
        UUID fleet = UUID.randomUUID();
        var inv = new ManagerInvitationService.Invitation(UUID.randomUUID(), me, "jane@acme.cm", "jane@acme.cm", "Jane",
                "Doe", List.of(fleet), "PENDING", null, null, null, null, null);
        when(invitations.invite(eq(me), any(), any())).thenReturn(Mono.just(inv));
        when(invitations.list(me)).thenReturn(Flux.just(inv));
        when(invitations.cancel(eq(me), any())).thenReturn(Mono.empty());
        var client = ControllerClient.bind(new ManagerInvitationController(invitations), TestAuth.admin(me));
        client.post().uri("/api/v1/admin/management/manager-invitations").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("identifier", "jane@acme.cm", "fleetIds", List.of(fleet.toString())))
                .exchange().expectStatus().isCreated()
                .expectBody().jsonPath("$.status").isEqualTo("PENDING");
        verify(invitations).invite(eq(me), any(), argThat(c -> "jane@acme.cm".equals(c.identifier())
                && List.of(fleet).equals(c.fleetIds())));
        client.get().uri("/api/v1/admin/management/manager-invitations").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$[0].identifier").isEqualTo("jane@acme.cm");
        client.delete().uri("/api/v1/admin/management/manager-invitations/" + inv.id()).exchange().expectStatus().isNoContent();
        verify(invitations).cancel(me, inv.id());
    }
}
