package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.SsoIdentity;
import com.yowyob.fleet.domain.ports.in.ManageFleetUseCase;
import com.yowyob.fleet.domain.ports.out.ExternalMembershipPort;
import com.yowyob.fleet.domain.ports.out.FleetManagerPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity;
import com.yowyob.fleet.infrastructure.config.KernelTokenHolder;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Admin invites an existing Yowyob One ID person as manager of some fleets. */
class ManagerInvitationServiceTest {

    FakeDb db = new FakeDb();
    CompanyScopeService companyScope = Reactive.mock(CompanyScopeService.class);
    ExternalMembershipPort membership = Reactive.mock(ExternalMembershipPort.class);
    FleetAgencyProvisioner agencies = Reactive.mock(FleetAgencyProvisioner.class);
    KernelTokenHolder ownerToken = Reactive.mock(KernelTokenHolder.class);
    SsoLocalAccounts accounts = Reactive.mock(SsoLocalAccounts.class);
    FleetManagerPersistencePort managers = Reactive.mock(FleetManagerPersistencePort.class);
    ManageFleetUseCase fleets = Reactive.mock(ManageFleetUseCase.class);
    ManagerInvitationService service;

    final UUID admin = UUID.randomUUID();
    final UUID company = UUID.randomUUID();
    final UUID org = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID agency = UUID.randomUUID();
    final UUID person = UUID.randomUUID();
    final UUID invitationId = UUID.randomUUID();
    final Map<String, Object> stored = new HashMap<>();

    @BeforeEach
    void setUp() {
        service = new ManagerInvitationService(db.client, companyScope, membership, agencies, ownerToken, accounts, managers, fleets);
        when(companyScope.requireOwnCompany(admin)).thenReturn(Mono.just(company));
        db.on("WHERE id = ANY(:ids) AND company_id = :c", row("n", 1L));
        db.on("WHERE company_id = :c AND LOWER(identifier) = :i", row("n", 0L));
        db.on("SELECT name FROM fleet.companies", row("name", "Acme"));
        db.on("SELECT kernel_agency_id FROM fleet.fleets", row("kernel_agency_id", agency));
        when(agencies.companyOrganization(company)).thenReturn(Mono.just(org));
        when(accounts.ensure(any(), any())).thenAnswer(inv -> Mono.just(UserLocalEntity.builder()
                .id(((SsoLocalAccounts.Person) inv.getArgument(0)).kernelUserId()).build()));
    }

    private void invitationRow(String status, UUID kernelUser) {
        db.on("SELECT * FROM fleet.manager_invitations WHERE id = :id", row("id", invitationId, "company_id", company,
                "identifier", "jane@acme.cm", "email", "jane@acme.cm", "first_name", "Jane", "last_name", "Doe",
                "fleet_ids", new UUID[] {fleet}, "status", status, "kernel_user_id", kernelUser));
    }

    private SsoIdentity caller() {
        return new SsoIdentity(admin, admin, "boss@acme.cm", "boss", null, org, null, "admin-token");
    }

    @Test
    @DisplayName("Kernel knows the person: employee record in the first fleet's agency, manager profile, fleets transferred")
    void inviteKnownPerson() {
        when(membership.isEnabled()).thenReturn(true);
        when(membership.inviteEmployee(eq(org), any(), eq("admin-token"))).thenReturn(Mono.just(
                new ExternalMembershipPort.Membership(UUID.randomUUID(), org, person, agency, "ACTIVE")));
        invitationRow("PENDING", person);
        StepVerifier.create(service.invite(admin, caller(), new ManagerInvitationService.InviteCommand(
                        "Jane@Acme.cm", "Jane", "Doe", null, List.of(fleet, fleet))))
                .expectNextCount(1).verifyComplete();
        verify(membership).inviteEmployee(eq(org), argThat(c -> "jane@acme.cm".equals(c.email()) && agency.equals(c.agencyId())),
                eq("admin-token"));
        assertEquals(person, db.last("SET kernel_user_id = COALESCE(:k, kernel_user_id)").bindings().get("k"));
        verify(managers).createProfile(person, "Acme", company);
        verify(fleets).assignFleetsToManager(List.of(fleet), person, company);
        assertEquals(person, db.last("SET status = 'ACCEPTED'").bindings().get("u"));
        UUID[] fleetsBound = (UUID[]) db.last("INSERT INTO fleet.manager_invitations").bindings().get("fleets");
        assertEquals(1, fleetsBound.length);
        verify(ownerToken, never()).getValidAccessToken();
    }

    @Test
    @DisplayName("Kernel refuses the admin token: owner fallback; still failing: invitation kept pending with the reason")
    void inviteKernelFailureStaysPending() {
        when(membership.isEnabled()).thenReturn(true);
        when(ownerToken.getValidAccessToken()).thenReturn(Mono.just("owner"));
        when(membership.inviteEmployee(any(), any(), any())).thenReturn(Mono.error(new IllegalStateException("403 Forbidden")));
        invitationRow("PENDING", null);
        StepVerifier.create(service.invite(admin, caller(), new ManagerInvitationService.InviteCommand(
                        "jane@acme.cm", "Jane", "Doe", null, List.of(fleet))))
                .assertNext(inv -> assertEquals("PENDING", inv.status())).verifyComplete();
        verify(membership).inviteEmployee(any(), any(), eq("owner"));
        assertEquals("403 Forbidden", db.last("SET kernel_sync_error = :e").bindings().get("e"));
        verify(managers, never()).createProfile(any(), any(), any());
    }

    @Test
    @DisplayName("Refusals: empty identifier, fleets of another company, pending invitation already there")
    void inviteRefusals() {
        StepVerifier.create(service.invite(admin, caller(), new ManagerInvitationService.InviteCommand(" ", null, null, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, "ONB_004")).verify();
        db.on("WHERE id = ANY(:ids) AND company_id = :c", row("n", 0L));
        StepVerifier.create(service.invite(admin, caller(), new ManagerInvitationService.InviteCommand("x@y.cm", null, null, null, List.of(fleet))))
                .expectErrorSatisfies(e -> assertCode(e, "ONB_006")).verify();
        db.on("WHERE id = ANY(:ids) AND company_id = :c", row("n", 1L));
        db.on("WHERE company_id = :c AND LOWER(identifier) = :i", row("n", 1L));
        StepVerifier.create(service.invite(admin, caller(), new ManagerInvitationService.InviteCommand("x@y.cm", null, null, null, List.of(fleet))))
                .expectErrorSatisfies(e -> assertCode(e, "ONB_005")).verify();
    }

    @Test
    @DisplayName("First One ID login of an invited person (matched by e-mail) accepts the invitation")
    void claimAtLogin() {
        db.on("WHERE status = 'PENDING'", row("id", invitationId, "company_id", company, "identifier", "jane@acme.cm",
                "email", "jane@acme.cm", "fleet_ids", new UUID[] {fleet}, "status", "PENDING"));
        invitationRow("ACCEPTED", person);
        SsoIdentity jane = new SsoIdentity(person, person, "JANE@acme.cm", "jane", null, org, null, "jane-token");
        StepVerifier.create(service.claim(jane))
                .assertNext(inv -> assertEquals("ACCEPTED", inv.status())).verifyComplete();
        assertEquals("jane@acme.cm", db.last("WHERE status = 'PENDING'").bindings().get("email"));
        verify(managers).createProfile(person, "Acme", company);
        verify(fleets).assignFleetsToManager(List.of(fleet), person, company);
    }

    @Test
    @DisplayName("An admin or a driver cannot be made manager")
    void claimRefusedForOtherRole() {
        db.on("WHERE status = 'PENDING'", row("id", invitationId, "company_id", company, "identifier", "jane@acme.cm",
                "email", "jane@acme.cm", "fleet_ids", new UUID[0], "status", "PENDING"));
        db.on("AS taken", row("taken", true));
        StepVerifier.create(service.claim(new SsoIdentity(person, person, "jane@acme.cm", null, null, org, null, "t")))
                .expectErrorSatisfies(e -> assertCode(e, "ONB_007")).verify();
        verify(managers, never()).createProfile(any(), any(), any());
    }

    private static void assertCode(Throwable e, String code) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(code, ((DomainException) e).getBusinessCode());
    }
}
