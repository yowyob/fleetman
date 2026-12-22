package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.FleetRole;
import com.yowyob.fleet.domain.model.SsoIdentity;
import com.yowyob.fleet.domain.ports.out.ExternalOrganizationPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.CompanyEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.SubscriptionPlanEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Onboarding of a Yowyob One ID user: the four states and the company activation. */
class OnboardingServiceTest {

    FakeDb db = new FakeDb();
    LocalRoleService roles = Reactive.mock(LocalRoleService.class);
    ManagerInvitationService invitations = Reactive.mock(ManagerInvitationService.class);
    SsoLocalAccounts accounts = Reactive.mock(SsoLocalAccounts.class);
    CompanyService companies = Reactive.mock(CompanyService.class);
    SubscriptionRegistrationService registrations = Reactive.mock(SubscriptionRegistrationService.class);
    ExternalOrganizationPort organizations = Reactive.mock(ExternalOrganizationPort.class);
    OnboardingService service;

    final UUID sub = UUID.randomUUID();
    final UUID org = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new OnboardingService(db.client, roles, invitations, accounts, companies, registrations, organizations);
        when(roles.localRoles(any())).thenReturn(Mono.just(EnumSet.noneOf(FleetRole.class)));
    }

    private SsoIdentity who(UUID organizationId) {
        return new SsoIdentity(sub, sub, "boss@acme.cm", "boss", null, organizationId, null, "tok");
    }

    private static List<SubscriptionRegistrationService.DocumentInput> docs() {
        return List.of(new SubscriptionRegistrationService.DocumentInput("ID_CARD", "1", "/f/1", "image/png", "cni.png", null, null, null, null),
                new SubscriptionRegistrationService.DocumentInput("CRIMINAL_RECORD", "2", "/f/2", "image/png", "c.png", null, null, null, null));
    }

    private OnboardingService.ActivateCompanyCommand command(List<SubscriptionRegistrationService.DocumentInput> documents) {
        return new OnboardingService.ActivateCompanyCommand("Acme Transport", null, null, "+237699000000", null, null, null,
                null, null, "Douala", "cm", null, null, documents);
    }

    @Test
    @DisplayName("Local role: READY with the company of the person")
    void ready() {
        UUID company = UUID.randomUUID();
        when(roles.localRoles(sub)).thenReturn(Mono.just(EnumSet.of(FleetRole.FLEET_MANAGER)));
        db.on("SELECT c.id, c.name, c.kernel_organization_id", row("id", company, "name", "Acme", "kernel_organization_id", org));
        StepVerifier.create(service.status(who(org)))
                .assertNext(s -> {
                    assertEquals(OnboardingService.State.READY, s.state());
                    assertEquals("FLEET_MANAGER", s.role());
                    assertEquals("Acme", s.organizationName());
                    assertEquals(company, s.companyId());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Token roles count too (password login kept for dev)")
    void readyFromTokenRoles() {
        StepVerifier.create(service.status(who(org), Set.of(FleetRole.FLEET_ADMIN)))
                .assertNext(s -> assertEquals("FLEET_ADMIN", s.role())).verifyComplete();
    }

    @Test
    @DisplayName("Unknown organisation: NEEDS_COMPANY with the organisation name read from the Kernel")
    void needsCompany() {
        when(organizations.isEnabled()).thenReturn(true);
        when(organizations.getOrganization(org, "tok")).thenReturn(Mono.just(
                new ExternalOrganizationPort.OrganizationInfo(org, null, "Acme SARL", "APPROVED", true)));
        StepVerifier.create(service.status(who(org)))
                .assertNext(s -> {
                    assertEquals(OnboardingService.State.NEEDS_COMPANY, s.state());
                    assertEquals(org, s.organizationId());
                    assertEquals("Acme SARL", s.organizationName());
                    assertNull(s.role());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Known organisation without FleetMan role: NO_ACCESS / NOT_INVITED")
    void noAccessNotInvited() {
        db.on("FROM fleet.companies WHERE kernel_organization_id = :o", row("id", UUID.randomUUID(), "name", "Acme"));
        StepVerifier.create(service.status(who(org)))
                .assertNext(s -> {
                    assertEquals(OnboardingService.State.NO_ACCESS, s.state());
                    assertEquals("NOT_INVITED", s.reason());
                    assertEquals("Acme", s.organizationName());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("No organisation in the session: NO_ACCESS / NO_ORGANIZATION; pending driver request is reported")
    void noAccessOtherReasons() {
        StepVerifier.create(service.status(who(null)))
                .assertNext(s -> assertEquals("NO_ORGANIZATION", s.reason())).verifyComplete();
        db.on("WHERE kernel_user_id = :u AND status = 'PENDING'", row("n", 1L));
        StepVerifier.create(service.status(who(null)))
                .assertNext(s -> assertEquals("DRIVER_REQUEST_PENDING", s.reason())).verifyComplete();
    }

    @Test
    @DisplayName("Company activated but not yet approved: PENDING_APPROVAL; rejected: NO_ACCESS / REJECTED")
    void pendingApproval() {
        UUID company = UUID.randomUUID();
        db.on("SELECT c.id, c.name, u.approval_status", row("id", company, "name", "Acme", "approval_status", "PENDING"));
        StepVerifier.create(service.status(who(org)))
                .assertNext(s -> {
                    assertEquals(OnboardingService.State.PENDING_APPROVAL, s.state());
                    assertEquals("FLEET_ADMIN", s.role());
                })
                .verifyComplete();
        db.on("SELECT c.id, c.name, u.approval_status", row("id", company, "name", "Acme", "approval_status", "REJECTED"));
        StepVerifier.create(service.status(who(org)))
                .assertNext(s -> assertEquals("REJECTED", s.reason())).verifyComplete();
    }

    @Test
    @DisplayName("A pending manager invitation is accepted at first login: READY as manager")
    void invitationClaimedAtLogin() {
        when(invitations.claim(any())).thenReturn(Mono.just(new ManagerInvitationService.Invitation(UUID.randomUUID(),
                UUID.randomUUID(), "boss@acme.cm", "boss@acme.cm", null, null, List.of(), "ACCEPTED", sub, null, sub, null, null)));
        StepVerifier.create(service.status(who(org)))
                .assertNext(s -> {
                    assertEquals(OnboardingService.State.READY, s.state());
                    assertEquals("FLEET_MANAGER", s.role());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Activation: local admin + pending company on the free plan, linked to the token organisation")
    void activateCompany() {
        UserLocalEntity user = UserLocalEntity.builder().id(sub).build();
        SubscriptionPlanEntity free = new SubscriptionPlanEntity();
        free.setId(UUID.randomUUID());
        when(accounts.ensure(any(), eq("PENDING"))).thenReturn(Mono.just(user));
        when(companies.firstFreePlan()).thenReturn(Mono.just(free));
        when(companies.createPending(eq(sub), eq("Acme Transport"), eq(free.getId()), any())).thenReturn(Mono.just(new CompanyEntity()));
        StepVerifier.create(service.activateCompany(who(org), command(docs())))
                .assertNext(s -> {
                    assertEquals(OnboardingService.State.PENDING_APPROVAL, s.state());
                    assertEquals(sub, s.companyId());
                })
                .verifyComplete();
        verify(companies).createPending(eq(sub), eq("Acme Transport"), eq(free.getId()), any());
        verify(registrations).saveDocuments(eq(sub), argThat(d -> d.size() == 2));
        var link = db.last("UPDATE fleet.companies SET kernel_organization_id = :org").bindings();
        assertEquals(org, link.get("org"));
        assertEquals("CM", link.get("country"));
        assertTrue(db.ran("SET approval_status = 'PENDING', is_active = TRUE"));
        verify(accounts).ensure(argThat(p -> sub.equals(p.kernelUserId()) && "boss@acme.cm".equals(p.email())), eq("PENDING"));
    }

    @Test
    @DisplayName("Activation refused: no organisation, organisation already used, missing documents, already a member")
    void activateCompanyRefusals() {
        StepVerifier.create(service.activateCompany(who(null), command(docs())))
                .expectErrorSatisfies(e -> assertCode(e, "ONB_001")).verify();
        StepVerifier.create(service.activateCompany(who(org), command(List.of())))
                .expectErrorSatisfies(e -> assertCode(e, "ONB_004")).verify();
        when(roles.localRoles(sub)).thenReturn(Mono.just(EnumSet.of(FleetRole.FLEET_DRIVER)));
        StepVerifier.create(service.activateCompany(who(org), command(docs())))
                .expectErrorSatisfies(e -> assertCode(e, "ONB_003")).verify();
        db.on("FROM fleet.companies WHERE kernel_organization_id = :o", row("id", UUID.randomUUID(), "name", "Acme"));
        StepVerifier.create(service.activateCompany(who(org), command(docs())))
                .expectErrorSatisfies(e -> assertCode(e, "ONB_002")).verify();
        verify(companies, never()).createPending(any(), any(), any(), any());
    }

    private static void assertCode(Throwable e, String code) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(code, ((DomainException) e).getBusinessCode());
    }
}
