package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.application.service.WorkRulesService;
import com.yowyob.fleet.domain.model.FleetZone;
import com.yowyob.fleet.domain.model.Schedule;
import com.yowyob.fleet.domain.ports.in.GeofenceAlertsUseCase;
import com.yowyob.fleet.domain.ports.in.GeofenceTrackingUseCase;
import com.yowyob.fleet.domain.ports.in.ManageFleetZonesUseCase;
import com.yowyob.fleet.domain.ports.in.ManageScheduleUseCase;
import com.yowyob.fleet.domain.ports.out.GeofencePlatformPort;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import com.yowyob.fleet.infrastructure.support.Tracked;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GeofenceAndScheduleControllerTest {

    private final UUID me = UUID.randomUUID();

    // ── Geofence ──────────────────────────────────────────────────────────

    private final ManageFleetZonesUseCase zones = mock(ManageFleetZonesUseCase.class);
    private final GeofenceAlertsUseCase alerts = mock(GeofenceAlertsUseCase.class);
    private final GeofenceTrackingUseCase tracking = mock(GeofenceTrackingUseCase.class);
    private final GeofencePlatformPort platform = mock(GeofencePlatformPort.class);
    private final WebTestClient geo = ControllerClient.bind(new GeofenceController(zones, alerts, tracking, platform),
            TestAuth.manager(me));
    private final UUID fleet = UUID.randomUUID();

    private FleetZone stored(FleetZone z) {
        return new FleetZone(UUID.randomUUID(), z.fleetId(), me, z.name(), z.shape(), z.centerLat(), z.centerLng(),
                z.radiusM(), z.vertices() == null ? List.of() : z.vertices(),
                z.alertOn() == null ? FleetZone.AlertOn.EXIT : z.alertOn(), true, LocalDateTime.now(), null);
    }

    @Test
    void createPolygonZone_readsLatLngVertices() {
        when(zones.create(eq(me), any())).thenAnswer(inv -> Mono.just(stored(inv.getArgument(1))));
        String body = """
                {"fleetId":"%s","name":"Zone Douala","shape":"POLYGON","alertOn":"ENTRY",
                 "vertices":[[4.0,9.65],[4.0,9.8],[4.12,9.8]]}
                """.formatted(fleet);
        geo.post().uri("/api/v1/geofence/zones").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isCreated()
                .expectBody().jsonPath("$.shape").isEqualTo("POLYGON").jsonPath("$.vertices[0][1]").isEqualTo(9.65);
        ArgumentCaptor<FleetZone> c = ArgumentCaptor.forClass(FleetZone.class);
        verify(zones).create(eq(me), c.capture());
        FleetZone z = c.getValue();
        assertEquals(fleet, z.fleetId());
        assertEquals(3, z.vertices().size());
        assertEquals(4.0, z.vertices().get(0).lat());
        assertEquals(9.65, z.vertices().get(0).lng());
        assertEquals(FleetZone.AlertOn.ENTRY, z.alertOn());
        assertNull(z.centerLat());
    }

    @Test
    void createCircleZone_readsCenterAndRadius() {
        when(zones.create(eq(me), any())).thenAnswer(inv -> Mono.just(stored(inv.getArgument(1))));
        String body = """
                {"fleetId":"%s","name":"Dépôt","shape":"CIRCLE","centerLat":4.07,"centerLng":9.66,"radiusM":800}
                """.formatted(fleet);
        geo.post().uri("/api/v1/geofence/zones").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isCreated();
        ArgumentCaptor<FleetZone> c = ArgumentCaptor.forClass(FleetZone.class);
        verify(zones).create(eq(me), c.capture());
        assertEquals(4.07, c.getValue().centerLat());
        assertEquals(800.0, c.getValue().radiusM());
        assertEquals(FleetZone.Shape.CIRCLE, c.getValue().shape());
        assertNull(c.getValue().alertOn(), "pas de défaut côté contrôleur : la validation l'exige");
    }

    @Test
    void zoneQueriesAlertsAndTracking_delegateWithCaller() {
        UUID zone = UUID.randomUUID();
        UUID alert = UUID.randomUUID();
        UUID vehicle = UUID.randomUUID();
        when(zones.list(me, null)).thenReturn(Flux.empty());
        when(zones.list(me, fleet)).thenReturn(Flux.empty());
        when(zones.delete(me, zone)).thenReturn(Mono.empty());
        when(alerts.list(me, fleet, null, true, false, 20)).thenReturn(Flux.empty());
        when(alerts.markRead(me, alert)).thenReturn(Mono.empty());
        when(alerts.markAllRead(me, null)).thenReturn(Mono.just(3L));
        when(tracking.status(me, vehicle)).thenReturn(Mono.just(
                new GeofenceTrackingUseCase.TrackingStatus(true, false, null, false, null, null, null)));
        when(platform.enabled()).thenReturn(true);

        geo.get().uri("/api/v1/geofence/my-zones").exchange().expectStatus().isOk();
        geo.get().uri("/api/v1/geofence/zones?fleetId={f}", fleet).exchange().expectStatus().isOk();
        geo.delete().uri("/api/v1/geofence/zones/{id}", zone).exchange().expectStatus().isNoContent();
        geo.get().uri("/api/v1/geofence/alerts?fleetId={f}&unreadOnly=true&limit=20", fleet).exchange().expectStatus().isOk();
        geo.patch().uri("/api/v1/geofence/alerts/{id}/read", alert).exchange().expectStatus().isNoContent();
        geo.patch().uri("/api/v1/geofence/alerts/read-all").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.updated").isEqualTo(3);
        geo.get().uri("/api/v1/geofence/vehicles/{v}/tracking", vehicle).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.tracked").isEqualTo(false);
        geo.get().uri("/api/v1/geofence/status").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.enabled").isEqualTo(true);

        verify(zones).delete(me, zone);
        verify(alerts).list(me, fleet, null, true, false, 20);
        verify(alerts).markRead(me, alert);
    }

    // ── Schedules ─────────────────────────────────────────────────────────

    private final ManageScheduleUseCase schedules = mock(ManageScheduleUseCase.class);
    private final AccessScopeService scope = mock(AccessScopeService.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final WorkRulesService workRules = mock(WorkRulesService.class);
    private final WebTestClient sched = ControllerClient.bind(new ScheduleController(schedules, scope, access, workRules), TestAuth.manager(me));
    private final UUID fleetId = UUID.randomUUID();

    private Schedule schedule(UUID id) {
        return new Schedule(id, fleetId, me, "Week 46", Schedule.PeriodType.WEEKLY, LocalDate.of(2026, 11, 9),
                LocalDate.of(2026, 11, 15), null, null, null, me);
    }

    private String body() {
        return "{\"fleetId\":\"" + fleetId + "\",\"title\":\"Week 46\",\"periodType\":\"WEEKLY\","
                + "\"startDate\":\"2026-11-09\",\"endDate\":\"2026-11-15\"}";
    }

    @Test
    void createSchedule_requiresFleetAccess() {
        UUID id = UUID.randomUUID();
        Tracked<Schedule> created = Tracked.of(schedule(id));
        when(schedules.createSchedule(any())).thenReturn(created.mono());
        when(workRules.ackSummary(any())).thenReturn(Mono.just(new WorkRulesService.AckSummary(4, 3, 1)));
        when(scope.assertFleetAccess(me, fleetId)).thenReturn(Mono.error(new AccessDeniedException("no")));
        sched.post().uri("/api/v1/schedules").contentType(MediaType.APPLICATION_JSON).bodyValue(body()).exchange().expectStatus().isForbidden();
        assertFalse(created.wasSubscribed());

        when(scope.assertFleetAccess(me, fleetId)).thenReturn(Mono.empty());
        sched.post().uri("/api/v1/schedules").contentType(MediaType.APPLICATION_JSON).bodyValue(body()).exchange().expectStatus().isCreated()
                .expectBody().jsonPath("$.id").isEqualTo(id.toString());
        sched.post().uri("/api/v1/schedules").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isBadRequest();
    }

    @Test
    void scheduleLifecycleAndListings() {
        UUID id = UUID.randomUUID();
        Schedule s = schedule(id);
        when(workRules.ackSummary(id)).thenReturn(Mono.just(new WorkRulesService.AckSummary(0, 0, 0)));
        when(access.assertScheduleAccess(me, id)).thenReturn(Mono.empty());
        when(scope.assertFleetAccess(me, fleetId)).thenReturn(Mono.empty());
        when(schedules.getById(id)).thenReturn(Mono.just(s));
        when(schedules.getAllByManager(me)).thenReturn(Flux.just(s));
        when(schedules.getAllByFleet(fleetId)).thenReturn(Flux.just(s));
        when(schedules.getByPeriod(me, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30))).thenReturn(Flux.just(s));
        when(schedules.publish(id)).thenReturn(Mono.just(s));
        when(schedules.archive(id)).thenReturn(Mono.just(s));
        when(schedules.update(any())).thenReturn(Mono.just(s));
        when(schedules.delete(id)).thenReturn(Mono.empty());

        sched.get().uri("/api/v1/schedules").exchange().expectStatus().isOk().expectBody().jsonPath("$.content.length()").isEqualTo(1);
        sched.get().uri("/api/v1/schedules/{id}", id).exchange().expectStatus().isOk();
        sched.get().uri("/api/v1/schedules/fleet/{f}", fleetId).exchange().expectStatus().isOk();
        sched.get().uri("/api/v1/schedules/range?start=2026-11-01&end=2026-11-30").exchange().expectStatus().isOk();
        sched.put().uri("/api/v1/schedules/{id}/publish", id).exchange().expectStatus().isOk();
        sched.patch().uri("/api/v1/schedules/{id}/publish", id).exchange().expectStatus().isOk();
        sched.put().uri("/api/v1/schedules/{id}/archive", id).exchange().expectStatus().isOk();
        sched.patch().uri("/api/v1/schedules/{id}/archive", id).exchange().expectStatus().isOk();
        sched.patch().uri("/api/v1/schedules/{id}", id).contentType(MediaType.APPLICATION_JSON).bodyValue(body()).exchange().expectStatus().isOk();
        sched.delete().uri("/api/v1/schedules/{id}", id).exchange().expectStatus().isNoContent();
        ArgumentCaptor<ManageScheduleUseCase.UpdateScheduleCommand> u = ArgumentCaptor.forClass(ManageScheduleUseCase.UpdateScheduleCommand.class);
        verify(schedules).update(u.capture());
        assertEquals("Week 46", u.getValue().title());
    }
}
