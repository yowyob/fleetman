package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.SubscriptionException;
import com.yowyob.fleet.domain.model.BillingCycle;
import com.yowyob.fleet.domain.ports.in.ManageSubscriptionPlanUseCase.*;
import com.yowyob.fleet.domain.ports.out.ExternalActorPort;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.ManagerSubscriptionResponse;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.PlanFeatureEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.SubscriptionPlanEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FleetManagerR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.PlanFeatureR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.SubscriptionPlanR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SubscriptionPlanServiceTest {

    SubscriptionPlanR2dbcRepository planRepo = Reactive.mock(SubscriptionPlanR2dbcRepository.class);
    PlanFeatureR2dbcRepository featureRepo = Reactive.mock(PlanFeatureR2dbcRepository.class);
    UserLocalR2dbcRepository userRepo = Reactive.mock(UserLocalR2dbcRepository.class);
    FleetManagerR2dbcRepository managerRepo = Reactive.mock(FleetManagerR2dbcRepository.class);
    SubscriptionRegistrationService registration = Reactive.mock(SubscriptionRegistrationService.class);
    ExternalActorPort actorPort = Reactive.mock(ExternalActorPort.class);
    PlanLimitGuard guard = Reactive.mock(PlanLimitGuard.class);
    FakeDb db = new FakeDb();
    SubscriptionPlanService service;

    final Map<UUID, SubscriptionPlanEntity> plans = new HashMap<>();
    final List<PlanFeatureEntity> features = new ArrayList<>();
    final UUID company = UUID.randomUUID();
    final UUID superAdmin = UUID.randomUUID();
    final UserLocalEntity user = new UserLocalEntity();

    @BeforeEach
    void setUp() {
        service = new SubscriptionPlanService(planRepo, featureRepo, userRepo, managerRepo, db.client,
                new SubscriptionJournal(db.client), registration, actorPort, guard);
        when(planRepo.save(any())).thenAnswer(inv -> {
            SubscriptionPlanEntity p = inv.getArgument(0);
            plans.put(p.getId(), p);
            return Mono.just(p);
        });
        when(planRepo.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(plans.get(inv.<UUID>getArgument(0))));
        when(planRepo.findAll()).thenAnswer(inv -> Flux.fromIterable(plans.values()));
        when(featureRepo.findByPlanId(any())).thenAnswer(inv -> Flux.defer(() -> Flux.fromIterable(features.stream()
                .filter(f -> f.getPlanId().equals(inv.getArgument(0))).toList())));
        when(featureRepo.save(any())).thenAnswer(inv -> {
            PlanFeatureEntity f = inv.getArgument(0);
            if (!features.contains(f)) features.add(f);
            return Mono.just(f);
        });
        user.setId(company);
        user.setEmail("ceo@acme.cm");
        when(userRepo.findById(company)).thenReturn(Mono.just(user));
        when(userRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(guard.getCompanySubscription(any())).thenReturn(Mono.just(usage(1, 3, 2)));
    }

    private ManagerSubscriptionResponse usage(int fleets, int vehicles, int drivers) {
        return new ManagerSubscriptionResponse(company, null, "Libre", "ACTIVE", null, null, 7, 999, false, true,
                0, 0, 0, fleets, vehicles, drivers, List.of(), null);
    }

    private SubscriptionPlanEntity plan(String name, String monthly, boolean active, int maxVehicles) {
        SubscriptionPlanEntity p = new SubscriptionPlanEntity();
        p.setId(UUID.randomUUID());
        p.setName(name);
        p.setMonthlyPrice(new BigDecimal(monthly));
        p.setAnnualPrice(new BigDecimal(monthly).signum() == 0 ? null : new BigDecimal(monthly).multiply(BigDecimal.TEN));
        p.setActive(active);
        p.setMaxFleets(1);
        p.setMaxVehicles(maxVehicles);
        p.setMaxDrivers(10);
        plans.put(p.getId(), p);
        return p;
    }

    private static void assertCode(Throwable e, DomainException expected) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(expected.getBusinessCode(), ((DomainException) e).getBusinessCode());
    }

    @Test
    @DisplayName("Creating a plan validates it, normalises currency and keeps only known features")
    void createPlan() {
        StepVerifier.create(service.createPlan(new CreatePlanCommand(" ", null, 1, 1, 1, null, null, null, null, null, null)))
                .expectError(SubscriptionException.class).verify();
        plan("Pro", "10000", true, 10);
        StepVerifier.create(service.createPlan(new CreatePlanCommand(" pro ", null, 1, 1, 1, BigDecimal.ONE, null, "eur", 1, true, null)))
                .expectErrorSatisfies(e -> assertCode(e, SubscriptionException.planNameTaken("x"))).verify();
        StepVerifier.create(service.createPlan(new CreatePlanCommand(" Starter ", " Small fleets ", 1, 5, 10,
                        new BigDecimal("5000"), new BigDecimal("50000"), null, 2, true,
                        List.of(new PlanFeatureCommand("TRIPS", "x", true), new PlanFeatureCommand("NOPE", "y", true),
                                new PlanFeatureCommand("DOCUMENTS", "z", false)))))
                .assertNext(p -> {
                    assertEquals("Starter", p.getName());
                    assertEquals("XAF", p.getCurrency());
                    assertEquals(List.of("TRIPS"), p.getIncludedFeatures());
                    assertEquals("Trajets", p.getFeatures());
                    assertTrue(p.isRecommended());
                })
                .verifyComplete();
        assertEquals(2, features.size());
    }

    @Test
    @DisplayName("A free plan drops any annual price; listing sorts by order then price")
    void freePlanAndListing() {
        StepVerifier.create(service.createPlan(new CreatePlanCommand("Free", null, 1, 2, 2, null, null, "xaf", 0, null, null)))
                .assertNext(p -> {
                    assertEquals(BigDecimal.ZERO, p.getMonthlyPrice());
                    assertNull(p.getAnnualPrice());
                    assertNull(p.getFeatures());
                })
                .verifyComplete();
        SubscriptionPlanEntity pro = plan("Pro", "20000", true, 50);
        pro.setSortOrder(1);
        StepVerifier.create(service.listPlans().map(p -> p.getName())).expectNext("Free", "Pro").verifyComplete();
        StepVerifier.create(service.getPlan(pro.getId())).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.getPlan(UUID.randomUUID())).expectErrorSatisfies(e -> assertCode(e, SubscriptionException.planNotFound())).verify();
    }

    @Test
    @DisplayName("Updating a plan keeps order and recommendation when not given; deactivation hides it")
    void updateAndDeactivate() {
        SubscriptionPlanEntity pro = plan("Pro", "20000", true, 50);
        pro.setSortOrder(4);
        pro.setRecommended(true);
        pro.setCurrency("XAF");
        PlanFeatureEntity stale = new PlanFeatureEntity();
        stale.setId(UUID.randomUUID());
        stale.setPlanId(pro.getId());
        stale.setFeatureKey("GEOFENCING");
        stale.setEnabled(true);
        features.add(stale);
        StepVerifier.create(service.updatePlan(pro.getId(), new UpdatePlanCommand("Pro+", "d", 2, 60, 80,
                        new BigDecimal("25000"), null, null, null, null, List.of(new PlanFeatureCommand("TRIPS", null, true)))))
                .assertNext(p -> {
                    assertEquals("Pro+", p.getName());
                    assertEquals(4, p.getSortOrder());
                    assertTrue(p.isRecommended());
                })
                .verifyComplete();
        verify(featureRepo).deleteAllById(List.of(stale.getId()));
        StepVerifier.create(service.updatePlan(UUID.randomUUID(), new UpdatePlanCommand("x", null, 1, 1, 1, null, null, null, null, null, null)))
                .expectError(SubscriptionException.class).verify();
        StepVerifier.create(service.deactivatePlan(pro.getId())).verifyComplete();
        assertFalse(pro.isActive());
        StepVerifier.create(service.getPlanFeatures(pro.getId()).count()).expectNext(2L).verifyComplete();
    }

    @Test
    @DisplayName("Assigning a plan requires an active plan, an available cycle and a usage that fits")
    void assignPlan() {
        SubscriptionPlanEntity inactive = plan("Old", "1000", false, 10);
        StepVerifier.create(service.assignPlanToManager(company, inactive.getId(), null))
                .expectErrorSatisfies(e -> assertCode(e, SubscriptionException.planInactive("x"))).verify();
        SubscriptionPlanEntity monthlyOnly = plan("Monthly", "1000", true, 10);
        monthlyOnly.setAnnualPrice(null);
        StepVerifier.create(service.assignPlanToManager(company, monthlyOnly.getId(), BillingCycle.ANNUAL))
                .expectErrorSatisfies(e -> assertCode(e, SubscriptionException.billingCycleUnavailable("x"))).verify();
        SubscriptionPlanEntity tiny = plan("Tiny", "1000", true, 2);
        StepVerifier.create(service.assignPlanToManager(company, tiny.getId(), null))
                .expectErrorSatisfies(e -> assertCode(e, SubscriptionException.usageExceedsPlan("x", "y"))).verify();
        StepVerifier.create(service.assignPlanToManager(company, UUID.randomUUID(), null)).expectError(SubscriptionException.class).verify();
    }

    @Test
    @DisplayName("Activation sets a period for paid plans and none for free plans, and reactivates the account")
    void activate() {
        SubscriptionPlanEntity pro = plan("Pro", "20000", true, 50);
        LocalDate start = LocalDate.of(2026, 11, 1);
        user.setActive(false);
        StepVerifier.create(service.activateSubscription(company, pro, BillingCycle.MONTHLY, start))
                .expectNext(BillingCycle.MONTHLY.periodEnd(start)).verifyComplete();
        assertTrue(user.isActive());
        assertEquals("MONTHLY", db.last("UPDATE fleet.companies").bindings().get("cycle"));
        SubscriptionPlanEntity free = plan("Free", "0", true, 50);
        StepVerifier.create(service.activateSubscription(company, free, BillingCycle.ANNUAL, start)).verifyComplete();
        assertNull(db.last("UPDATE fleet.companies").bindings().get("end"));
    }

    @Test
    @DisplayName("Approval uses the requested plan and cycle, journals it and grants the admin role best-effort")
    void approve() {
        SubscriptionPlanEntity pro = plan("Pro", "20000", true, 50);
        db.on("SELECT requested_plan_id", row("requested_plan_id", pro.getId()));
        db.on("SELECT requested_billing_cycle", row("requested_billing_cycle", "ANNUAL"));
        when(actorPort.assignPlatformRole(company, "FLEET_ADMIN")).thenReturn(Mono.error(new RuntimeException("kernel")));
        StepVerifier.create(service.approveSubscription(new ApproveSubscriptionCommand(company, superAdmin, null, null)))
                .verifyComplete();
        assertEquals("APPROVED", user.getApprovalStatus());
        assertEquals(superAdmin, user.getApprovedBy());
        assertEquals("ANNUAL", db.last("UPDATE fleet.companies").bindings().get("cycle"));
        assertEquals("REQUEST_APPROVED", db.last("INSERT INTO fleet.subscription_events").bindings().get("type"));
    }

    @Test
    @DisplayName("Without requested plan, approval falls back to the first free active plan")
    void approve_freeFallback() {
        plan("Pro", "20000", true, 50);
        SubscriptionPlanEntity free = plan("Free", "0", true, 50);
        StepVerifier.create(service.approveSubscription(new ApproveSubscriptionCommand(company, superAdmin, null, BillingCycle.MONTHLY)))
                .verifyComplete();
        assertEquals(free.getId(), db.last("UPDATE fleet.companies").bindings().get("planId"));
        StepVerifier.create(service.approveSubscription(new ApproveSubscriptionCommand(UUID.randomUUID(), superAdmin, null, null)))
                .expectError(RuntimeException.class).verify();
    }

    @Test
    @DisplayName("Rejection records the reason, journals it and emails the applicant")
    void reject() {
        StepVerifier.create(service.rejectSubscription(new RejectSubscriptionCommand(company, superAdmin, "Incomplete", null, " ")))
                .verifyComplete();
        assertEquals("REJECTED", user.getApprovalStatus());
        assertFalse(user.isActive());
        verify(registration).sendRejectionEmail("ceo@acme.cm", "Votre demande d'inscription FleetMan a été rejetée", "Incomplete");
        assertEquals("Incomplete", db.last("INSERT INTO fleet.subscription_events").bindings().get("reason"));
        StepVerifier.create(service.rejectSubscription(new RejectSubscriptionCommand(UUID.randomUUID(), superAdmin, "x", null, null)))
                .expectError(RuntimeException.class).verify();
    }

    @Test
    @DisplayName("Pending, history and active subscription lists map database rows")
    void lists() {
        UUID requested = UUID.randomUUID();
        db.on("WHERE u.approval_status = 'PENDING'", row("id", company, "username", "ceo", "email", "e", "first_name", null,
                "last_name", "L", "company_name", "ACME", "plan_id", requested, "created_at", LocalDateTime.of(2026, 11, 1, 8, 0)));
        db.on("WHERE u.approval_status IN ('APPROVED', 'REJECTED')", row("id", company, "username", "ceo", "email", "e",
                "first_name", "F", "last_name", "L", "company_name", null, "processed_at", Instant.parse("2026-11-01T08:00:00Z"),
                "status", "APPROVED", "plan_name", "Pro", "rejection_reason", null, "processed_by", "root"));
        db.on("WHERE c.subscription_status IN ('ACTIVE', 'EXPIRED')", row("user_id", company, "company_name", "ACME",
                "email", "e", "plan_name", null, "subscription_status", "ACTIVE", "subscription_start", "2026-11-01",
                "subscription_end", LocalDate.now().plusDays(10).toString()));
        StepVerifier.create(service.listPendingSubscriptions())
                .assertNext(p -> {
                    assertEquals("ACME", p.companyName());
                    assertEquals("", p.firstName());
                })
                .verifyComplete();
        StepVerifier.create(service.listSubscriptionHistory())
                .assertNext(h -> assertEquals("Pro", h.planName())).verifyComplete();
        StepVerifier.create(service.listActiveSubscriptions())
                .assertNext(a -> {
                    assertEquals("-", a.planName());
                    assertEquals(10, a.daysUntilExpiry());
                })
                .verifyComplete();
    }
}
