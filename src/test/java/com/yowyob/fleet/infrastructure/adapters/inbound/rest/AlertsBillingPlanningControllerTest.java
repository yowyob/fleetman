package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.CompanyScopeService;
import com.yowyob.fleet.application.service.PlanningToolsService;
import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.application.service.SubscriptionAdminService;
import com.yowyob.fleet.application.service.WorkRulesService;
import com.yowyob.fleet.domain.model.AlertEvent;
import com.yowyob.fleet.domain.model.AlertRule;
import com.yowyob.fleet.domain.model.WorkTimeRules;
import com.yowyob.fleet.domain.ports.in.ManageAlertRuleUseCase;
import com.yowyob.fleet.domain.ports.in.ManageMaintenancePlanUseCase;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.SubscriptionAdminDtos;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import com.yowyob.fleet.infrastructure.support.Tracked;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AlertsBillingPlanningControllerTest {

    private static final Answer<Object> EMPTY = inv -> {
        Class<?> type = inv.getMethod().getReturnType();
        if (type == Flux.class) return Flux.empty();
        if (type == Mono.class) return Mono.empty();
        return null;
    };

    private final UUID me = UUID.randomUUID();
    private final ResourceAccessService access = mock(ResourceAccessService.class);

    // ── Preventive maintenance alerts ─────────────────────────────────────

    @Test
    void maintenanceAlerts_scopedReadsAndEvaluation() {
        ManageMaintenancePlanUseCase plans = mock(ManageMaintenancePlanUseCase.class, EMPTY);
        WebTestClient c = ControllerClient.bind(new MaintenanceAlertController(plans, access), TestAuth.manager(me));
        UUID alert = UUID.randomUUID();
        UUID vehicle = UUID.randomUUID();
        UUID fleet = UUID.randomUUID();
        UUID maintenance = UUID.randomUUID();
        when(access.assertMaintenanceAlertAccess(me, alert)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertFleetAccess(me, fleet)).thenReturn(Mono.error(new AccessDeniedException("no")));
        String base = "/api/v1/preventive-maintenance/alerts";
        c.get().uri(base).exchange().expectStatus().isOk();
        c.get().uri(base + "/urgent").exchange().expectStatus().isOk();
        c.get().uri(base + "/{id}", alert).exchange().expectStatus().isOk();
        c.get().uri(base + "/vehicle/{v}", vehicle).exchange().expectStatus().isOk();
        c.get().uri(base + "/fleet/{f}", fleet).exchange().expectStatus().isForbidden();
        c.patch().uri(base + "/{id}/resolve?maintenanceId={m}", alert, maintenance).exchange().expectStatus().isOk();
        c.post().uri(base + "/evaluate/vehicle/{v}", vehicle).exchange().expectStatus().isOk();
        c.post().uri(base + "/evaluate/all").exchange().expectStatus().isOk();
        verify(plans).resolveAlert(alert, maintenance);
        verify(plans).evaluateAllPlans(me);
    }

    // ── Alert events ──────────────────────────────────────────────────────

    @Test
    void alertEvents_ownershipCheckedOnSingleEventActions() {
        ManageAlertRuleUseCase rules = mock(ManageAlertRuleUseCase.class);
        WebTestClient c = ControllerClient.bind(new AlertEventController(rules, access), TestAuth.manager(me));
        UUID other = UUID.randomUUID();
        AlertEvent foreign = new AlertEvent(UUID.randomUUID(), null, "Rule", other, AlertRule.TriggerType.FUEL_ANOMALY,
                AlertRule.ActionType.IN_APP_NOTIFICATION, "Fuel", "msg", null, null, AlertEvent.ReadStatus.UNREAD, null, null);
        AlertEvent mine = new AlertEvent(UUID.randomUUID(), null, "Rule", me, AlertRule.TriggerType.FUEL_ANOMALY,
                AlertRule.ActionType.IN_APP_NOTIFICATION, "Fuel", "msg", null, null, AlertEvent.ReadStatus.UNREAD, null, null);
        Tracked<AlertEvent> dismissed = Tracked.of(foreign);
        when(rules.getEventById(foreign.getId())).thenReturn(Mono.just(foreign));
        when(rules.getEventById(mine.getId())).thenReturn(Mono.just(mine));
        when(access.assertOwner(me, other)).thenReturn(Mono.error(new AccessDeniedException("no")));
        when(access.assertOwner(me, me)).thenReturn(Mono.empty());
        when(rules.dismiss(foreign.getId())).thenReturn(dismissed.mono());
        when(rules.markAsRead(mine.getId())).thenReturn(Mono.just(mine));
        when(rules.dismiss(mine.getId())).thenReturn(Mono.just(mine));
        when(rules.getAllEvents(me)).thenReturn(Flux.just(mine));
        when(rules.getUnreadEvents(me)).thenReturn(Flux.just(mine));
        when(rules.countUnread(me)).thenReturn(Mono.just(4L));
        when(rules.markAllAsRead(me)).thenReturn(Mono.just(4L));
        String base = "/api/v1/alerts/events";

        c.patch().uri(base + "/{id}/dismiss", foreign.getId()).exchange().expectStatus().isForbidden();
        c.get().uri(base + "/{id}", foreign.getId()).exchange().expectStatus().isForbidden();
        assertFalse(dismissed.wasSubscribed());
        c.get().uri(base + "/{id}", mine.getId()).exchange().expectStatus().isOk();
        c.patch().uri(base + "/{id}/read", mine.getId()).exchange().expectStatus().isOk();
        c.patch().uri(base + "/{id}/dismiss", mine.getId()).exchange().expectStatus().isOk();
        c.get().uri(base).exchange().expectStatus().isOk().expectBody().jsonPath("$[0].title").isEqualTo("Fuel");
        c.get().uri(base + "/unread").exchange().expectStatus().isOk();
        c.get().uri(base + "/count-unread").exchange().expectStatus().isOk().expectBody().jsonPath("$.count").isEqualTo(4);
        c.patch().uri(base + "/read-all").exchange().expectStatus().isOk().expectBody().jsonPath("$.markedCount").isEqualTo(4);
    }

    // ── Super admin billing ───────────────────────────────────────────────

    @Test
    void billing_actionsAreAttributedToTheSuperAdmin() {
        SubscriptionAdminService billing = mock(SubscriptionAdminService.class, EMPTY);
        when(billing.sendDueReminders()).thenReturn(Mono.just(3L));
        WebTestClient c = ControllerClient.bind(new SuperAdminBillingController(billing), TestAuth.superAdmin(me));
        UUID company = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        String base = "/api/v1/admin/super/billing";
        c.get().uri(base + "/overview").exchange().expectStatus().isOk();
        c.get().uri(base + "/companies").exchange().expectStatus().isOk();
        c.get().uri(base + "/companies/{id}", company).exchange().expectStatus().isOk();
        c.post().uri(base + "/companies/{id}/plan", company).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"planId\":\"" + UUID.randomUUID() + "\",\"billingCycle\":\"MONTHLY\"}").exchange().expectStatus().isOk();
        c.post().uri(base + "/companies/{id}/extend", company).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"days\":30,\"reason\":\"goodwill\"}").exchange().expectStatus().isOk();
        c.post().uri(base + "/companies/{id}/suspend", company).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"unpaid\"}").exchange().expectStatus().isOk();
        c.post().uri(base + "/companies/{id}/reactivate", company).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"paid\"}").exchange().expectStatus().isOk();
        c.post().uri(base + "/companies/{id}/remind", company).exchange().expectStatus().isOk();
        c.post().uri(base + "/reminders/run").exchange().expectStatus().isOk().expectBody().jsonPath("$.sent").isEqualTo(3);
        c.get().uri(base + "/orders").exchange().expectStatus().isOk();
        c.post().uri(base + "/orders/{id}/record-payment", order).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"method\":\"MOMO\",\"reference\":\"R1\"}").exchange().expectStatus().isOk();
        c.post().uri(base + "/orders/{id}/cancel", order).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"dup\"}").exchange().expectStatus().isOk();
        verify(billing).extend(company, me, new SubscriptionAdminDtos.ExtendRequest(30, "goodwill"));
        verify(billing).suspend(company, me, "unpaid");
        verify(billing).cancelOrder(order, me, "dup");
    }

    // ── Planning tools ────────────────────────────────────────────────────

    @Test
    void planningTools_useTheCallerCompany() {
        PlanningToolsService tools = mock(PlanningToolsService.class, EMPTY);
        WorkRulesService workRules = mock(WorkRulesService.class, EMPTY);
        CompanyScopeService companyScope = mock(CompanyScopeService.class);
        AccessScopeService accessScope = mock(AccessScopeService.class);
        UUID company = UUID.randomUUID();
        UUID local = UUID.randomUUID();
        UUID template = UUID.randomUUID();
        UUID schedule = UUID.randomUUID();
        when(companyScope.resolveCompanyId(me)).thenReturn(Mono.just(company));
        when(companyScope.requireOwnCompany(me)).thenReturn(Mono.just(company));
        when(accessScope.resolveLocalUserId(me)).thenReturn(Mono.just(local));
        when(access.assertScheduleAccess(me, schedule)).thenReturn(Mono.error(new AccessDeniedException("no")));
        when(workRules.acknowledge(local, schedule, null)).thenReturn(Mono.just(5L));
        WebTestClient c = ControllerClient.bind(new PlanningToolsController(tools, workRules, companyScope, access, accessScope),
                TestAuth.admin(me));

        c.get().uri("/api/v1/planning/shift-templates").exchange().expectStatus().isOk();
        c.post().uri("/api/v1/planning/shift-templates").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\":\"Morning\",\"startTime\":\"06:00:00\",\"endTime\":\"14:00:00\"}").exchange().expectStatus().isCreated();
        c.put().uri("/api/v1/planning/shift-templates/{id}", template).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\":\"Night\",\"startTime\":\"22:00:00\",\"endTime\":\"06:00:00\"}").exchange().expectStatus().isOk();
        c.delete().uri("/api/v1/planning/shift-templates/{id}", template).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/organization/work-rules").exchange().expectStatus().isOk();
        c.put().uri("/api/v1/organization/work-rules").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"maxShiftHours\":10,\"minRestHours\":11,\"maxWeeklyHours\":48,\"maxConsecutiveDays\":6}")
                .exchange().expectStatus().isOk();
        c.post().uri("/api/v1/schedules/{id}/duplicate", schedule).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"startDate\":\"2026-11-16\",\"title\":\"Copy\"}").exchange().expectStatus().isForbidden();
        c.post().uri("/api/v1/schedules/{id}/acknowledge", schedule).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.acknowledged").isEqualTo(5);

        verify(tools).saveTemplate(company, null, "Morning", LocalTime.of(6, 0), LocalTime.of(14, 0));
        verify(tools).saveTemplate(company, template, "Night", LocalTime.of(22, 0), LocalTime.of(6, 0));
        verify(tools).deleteTemplate(company, template);
        verify(workRules).updateLimits(company, new WorkTimeRules.Limits(10, 11, 48, 6));
        verify(tools, org.mockito.Mockito.never()).duplicate(any(), any(), eq(LocalDate.of(2026, 11, 16)), any());
    }
}
