package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.application.service.TripAvailabilityService;
import com.yowyob.fleet.application.service.TripStopService;
import com.yowyob.fleet.domain.model.AlertRule;
import com.yowyob.fleet.domain.model.MaintenancePlan;
import com.yowyob.fleet.domain.ports.in.ManageAlertRuleUseCase;
import com.yowyob.fleet.domain.ports.in.ManageMaintenancePlanUseCase;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import com.yowyob.fleet.infrastructure.support.Tracked;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PlanStopAndAlertRuleControllerTest {

    private static final Answer<Object> EMPTY = inv -> {
        Class<?> type = inv.getMethod().getReturnType();
        if (type == Flux.class) return Flux.empty();
        if (type == Mono.class) return Mono.empty();
        return null;
    };

    private final UUID me = UUID.randomUUID();
    private final UUID fleet = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();

    // ── Preventive maintenance plans ──────────────────────────────────────

    private final ManageMaintenancePlanUseCase plans = mock(ManageMaintenancePlanUseCase.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final WebTestClient planClient = ControllerClient.bind(new MaintenancePlanController(plans, access), TestAuth.manager(me));

    private MaintenancePlan plan() {
        return new MaintenancePlan(UUID.randomUUID(), MaintenancePlan.MaintenanceType.OIL_CHANGE, MaintenancePlan.PlanScope.FLEET,
                fleet, null, me, null, null, 10000, null, null, null, true, null, null);
    }

    @Test
    void planCreate_checksFleetAndVehicleScope() {
        Tracked<MaintenancePlan> created = Tracked.of(plan());
        when(plans.createPlan(any())).thenReturn(created.mono());
        when(access.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.error(new AccessDeniedException("no")));
        String body = "{\"maintenanceType\":\"OIL_CHANGE\",\"scope\":\"VEHICLE\",\"fleetId\":\"" + fleet
                + "\",\"vehicleId\":\"" + vehicle + "\",\"intervalKm\":10000}";
        planClient.post().uri("/api/v1/preventive-maintenance/plans").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isForbidden();
        assertFalse(created.wasSubscribed());

        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        planClient.post().uri("/api/v1/preventive-maintenance/plans").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isCreated().expectBody().jsonPath("$.maintenanceType").isEqualTo("OIL_CHANGE");
        planClient.post().uri("/api/v1/preventive-maintenance/plans").contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
                .exchange().expectStatus().isBadRequest();
    }

    @Test
    void planReadsAndMutations() {
        MaintenancePlan p = plan();
        UUID id = p.getId();
        when(access.assertMaintenancePlanAccess(me, id)).thenReturn(Mono.empty());
        when(access.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(plans.getPlansByManager(me)).thenReturn(Flux.just(p));
        when(plans.getPlanById(id)).thenReturn(Mono.just(p));
        when(plans.getPlansByFleet(fleet)).thenReturn(Flux.just(p));
        when(plans.getPlansByVehicle(vehicle)).thenReturn(Flux.empty());
        when(plans.updatePlan(any())).thenReturn(Mono.just(p));
        when(plans.togglePlan(id, false)).thenReturn(Mono.just(p));
        when(plans.deletePlan(id)).thenReturn(Mono.empty());
        String base = "/api/v1/preventive-maintenance/plans";
        planClient.get().uri(base).exchange().expectStatus().isOk();
        planClient.get().uri(base + "/{id}", id).exchange().expectStatus().isOk();
        planClient.get().uri(base + "/fleet/{f}", fleet).exchange().expectStatus().isOk();
        planClient.get().uri(base + "/vehicle/{v}", vehicle).exchange().expectStatus().isOk();
        planClient.put().uri(base + "/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"label\":\"Oil\",\"intervalKm\":8000,\"active\":true}").exchange().expectStatus().isOk();
        planClient.patch().uri(base + "/{id}/toggle?active=false", id).exchange().expectStatus().isOk();
        planClient.delete().uri(base + "/{id}", id).exchange().expectStatus().isNoContent();
        ArgumentCaptor<ManageMaintenancePlanUseCase.UpdatePlanCommand> u = ArgumentCaptor.forClass(ManageMaintenancePlanUseCase.UpdatePlanCommand.class);
        verify(plans).updatePlan(u.capture());
        assertEquals(8000, u.getValue().intervalKm());
    }

    // ── Trip stops ────────────────────────────────────────────────────────

    private final TripStopService stops = mock(TripStopService.class, EMPTY);
    private final TripAvailabilityService availability = mock(TripAvailabilityService.class, EMPTY);
    private final WebTestClient stopClient = ControllerClient.bind(new TripStopController(stops, availability), TestAuth.manager(me));
    private final UUID trip = UUID.randomUUID();
    private final UUID stop = UUID.randomUUID();

    @Test
    void availability_rejectsReturnBeforeDeparture() {
        stopClient.get().uri("/api/v1/trips/availability?startDate=2026-11-10&startTime=10:00:00&scheduledReturn=2026-11-10T09:00:00")
                .exchange().expectStatus().is4xxClientError();
        verifyNoInteractions(availability);
        stopClient.get().uri("/api/v1/trips/availability?startDate=2026-11-10&startTime=08:00:00&scheduledReturn=2026-11-10T18:00:00&vehicleId={v}", vehicle)
                .exchange().expectStatus().isOk();
        ArgumentCaptor<TripAvailabilityService.Query> q = ArgumentCaptor.forClass(TripAvailabilityService.Query.class);
        verify(availability).find(eq(me), q.capture());
        assertEquals(LocalDateTime.of(2026, 11, 10, 8, 0), q.getValue().start());
        assertEquals(vehicle, q.getValue().vehicleId());
    }

    @Test
    void stopLifecycle_delegatesWithCaller() {
        String base = "/api/v1/trips/" + trip;
        UUID detail = UUID.randomUUID();
        stopClient.get().uri(base + "/stops").exchange().expectStatus().isOk();
        stopClient.post().uri(base + "/stops").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"stop\":{\"stopType\":\"DELIVERY\",\"location\":\"Douala\"},\"position\":1,"
                        + "\"lines\":[{\"itemType\":\"BOX\",\"quantity\":2}]}").exchange().expectStatus().isOk();
        stopClient.post().uri(base + "/stops").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"stop\":{\"stopType\":\"DELIVERY\",\"location\":\"\"}}").exchange().expectStatus().isBadRequest();
        stopClient.put().uri(base + "/stops/{s}", stop).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"stopType\":\"PICKUP\",\"location\":\"Edea\"}").exchange().expectStatus().isOk();
        stopClient.delete().uri(base + "/stops/{s}", stop).exchange().expectStatus().isOk();
        stopClient.put().uri(base + "/stops/order").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"stopIds\":[\"" + stop + "\"]}").exchange().expectStatus().isOk();
        stopClient.post().uri(base + "/stops/{s}/arrive", stop).exchange().expectStatus().isOk();
        stopClient.post().uri(base + "/stops/{s}/complete", stop).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"recipientName\":\"Bob\",\"lines\":[{\"detailId\":\"" + detail + "\",\"quantity\":1,\"shortageReason\":\"broken\"}]}")
                .exchange().expectStatus().isOk();
        stopClient.post().uri(base + "/stops/{s}/fail", stop).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"closed\"}").exchange().expectStatus().isOk();
        stopClient.post().uri(base + "/stops/{s}/skip", stop).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"rain\"}").exchange().expectStatus().isOk();
        verify(stops).arrive(trip, stop, me, null);
        verify(stops).reorder(trip, me, List.of(stop));
        verify(stops).fail(trip, stop, me, "closed", null);
        ArgumentCaptor<TripStopService.CompleteCommand> c = ArgumentCaptor.forClass(TripStopService.CompleteCommand.class);
        verify(stops).complete(eq(trip), eq(stop), eq(me), c.capture());
        assertEquals("broken", c.getValue().lines().get(0).shortageReason());
    }

    @Test
    void manifestLines_requireAStop() {
        String base = "/api/v1/trips/" + trip + "/details";
        UUID detail = UUID.randomUUID();
        stopClient.post().uri(base).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"itemType\":\"BOX\",\"quantity\":1}").exchange().expectStatus().is4xxClientError();
        verifyNoInteractions(stops);
        stopClient.post().uri(base).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"stopId\":\"" + stop + "\",\"itemType\":\"BOX\",\"quantity\":1}").exchange().expectStatus().isOk();
        stopClient.put().uri(base + "/{d}", detail).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"stopId\":\"" + stop + "\",\"itemType\":\"BOX\",\"quantity\":3}").exchange().expectStatus().isOk();
        stopClient.delete().uri(base + "/{d}", detail).exchange().expectStatus().isOk();
        verify(stops).deleteLine(trip, detail, me);
    }

    // ── Alert rules ───────────────────────────────────────────────────────

    private final ManageAlertRuleUseCase rules = mock(ManageAlertRuleUseCase.class);
    private final WebTestClient ruleClient = ControllerClient.bind(new AlertRuleController(rules, access), TestAuth.manager(me));

    private AlertRule rule(UUID owner) {
        return new AlertRule(UUID.randomUUID(), "Docs", null, owner, AlertRule.TriggerType.DOCUMENT_EXPIRY,
                AlertRule.ActionType.EMAIL, AlertRule.TargetRole.MANAGER, true, false, "30", null, null);
    }

    @Test
    void alertRules_ownershipIsCheckedBeforeMutations() {
        UUID other = UUID.randomUUID();
        AlertRule foreign = rule(other);
        Tracked<Void> deleted = Tracked.of(null);
        when(rules.getRuleById(foreign.getId())).thenReturn(Mono.just(foreign));
        when(access.assertOwner(me, other)).thenReturn(Mono.error(new AccessDeniedException("not yours")));
        when(rules.deleteRule(foreign.getId())).thenReturn(deleted.mono());
        ruleClient.delete().uri("/api/v1/alerts/rules/{id}", foreign.getId()).exchange().expectStatus().isForbidden();
        assertFalse(deleted.wasSubscribed());

        AlertRule mine = rule(me);
        when(rules.getRuleById(mine.getId())).thenReturn(Mono.just(mine));
        when(access.assertOwner(me, me)).thenReturn(Mono.empty());
        when(rules.updateRule(any())).thenReturn(Mono.just(mine));
        when(rules.toggleRule(mine.getId(), false)).thenReturn(Mono.just(mine));
        when(rules.deleteRule(mine.getId())).thenReturn(Mono.empty());
        String base = "/api/v1/alerts/rules/" + mine.getId();
        ruleClient.get().uri(base).exchange().expectStatus().isOk().expectBody().jsonPath("$.name").isEqualTo("Docs");
        ruleClient.put().uri(base).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\":\"Docs 2\",\"actionType\":\"EMAIL\",\"targetRole\":\"ADMIN\"}").exchange().expectStatus().isOk();
        ruleClient.patch().uri(base + "/toggle?active=false").exchange().expectStatus().isOk();
        ruleClient.delete().uri(base).exchange().expectStatus().isNoContent();
    }

    @Test
    void alertRules_createListAndProvisionDefaults() {
        when(rules.createRule(any())).thenReturn(Mono.just(rule(me)));
        when(rules.getRulesByManager(me)).thenReturn(Flux.just(rule(me)));
        when(rules.provisionDefaultRules(me)).thenReturn(Mono.empty());
        ruleClient.post().uri("/api/v1/alerts/rules").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\":\"Docs\",\"triggerType\":\"DOCUMENT_EXPIRY\",\"actionType\":\"EMAIL\",\"targetRole\":\"MANAGER\",\"conditionValue\":\"30\"}")
                .exchange().expectStatus().isCreated();
        ArgumentCaptor<ManageAlertRuleUseCase.CreateRuleCommand> c = ArgumentCaptor.forClass(ManageAlertRuleUseCase.CreateRuleCommand.class);
        verify(rules).createRule(c.capture());
        assertEquals(me, c.getValue().managerId());
        ruleClient.post().uri("/api/v1/alerts/rules").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\":\"\"}").exchange().expectStatus().isBadRequest();
        ruleClient.get().uri("/api/v1/alerts/rules").exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(1);
        ruleClient.post().uri("/api/v1/alerts/rules/provision-defaults").exchange().expectStatus().isNoContent();
    }
}
