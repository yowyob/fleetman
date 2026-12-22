package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.PlanningToolsService;
import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.application.service.WorkRulesService;
import com.yowyob.fleet.domain.model.Assignment;
import com.yowyob.fleet.domain.model.WorkTimeRules;
import com.yowyob.fleet.domain.ports.in.ManageAssignmentUseCase;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import com.yowyob.fleet.infrastructure.support.Tracked;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AssignmentControllerTest {

    private final ManageAssignmentUseCase assignments = mock(ManageAssignmentUseCase.class);
    private final AccessScopeService scope = mock(AccessScopeService.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final WorkRulesService workRules = mock(WorkRulesService.class);
    private final PlanningToolsService planning = mock(PlanningToolsService.class);
    private final com.yowyob.fleet.application.service.AssignmentOccupancyService occupancy =
            mock(com.yowyob.fleet.application.service.AssignmentOccupancyService.class);
    private final UUID me = UUID.randomUUID();
    private final UUID fleet = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();
    private final UUID driver = UUID.randomUUID();
    private final UUID schedule = UUID.randomUUID();
    private final LocalDateTime start = LocalDateTime.of(2026, 11, 10, 8, 0);

    private WebTestClient client(Authentication auth) {
        return ControllerClient.bind(new AssignmentController(assignments, scope, access, workRules, planning, occupancy), auth);
    }

    private Assignment assignment(UUID id, UUID driverId) {
        return new Assignment(id, schedule, fleet, vehicle, driverId, start, start.plusHours(8),
                Assignment.Status.PENDING, null, "notes", null);
    }

    @BeforeEach
    void enrichment() {
        when(assignments.countLinkedTrips(any())).thenReturn(Mono.just(2L));
        when(workRules.extras(any())).thenReturn(Mono.just(new WorkRulesService.Extras(null, "swap", null, null, null)));
    }

    private String createBody(UUID scheduleId) {
        return "{\"fleetId\":\"" + fleet + "\",\"vehicleId\":\"" + vehicle + "\",\"driverId\":\"" + driver + "\","
                + (scheduleId != null ? "\"scheduleId\":\"" + scheduleId + "\"," : "")
                + "\"startDatetime\":\"2026-11-10T08:00:00\",\"endDatetime\":\"2026-11-10T16:00:00\"}";
    }

    @Test
    void create_checksEveryResourceThenEnrichesResponse() {
        UUID id = UUID.randomUUID();
        when(scope.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.empty());
        when(access.assertScheduleAccess(me, schedule)).thenReturn(Mono.empty());
        when(assignments.createAssignment(any())).thenReturn(Mono.just(assignment(id, driver)));

        client(TestAuth.manager(me)).post().uri("/api/v1/assignments").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(createBody(schedule)).exchange().expectStatus().isCreated()
                .expectBody().jsonPath("$.id").isEqualTo(id.toString());

        verify(scope).assertFleetAccess(me, fleet);
        verify(access).assertScheduleAccess(me, schedule);
        ArgumentCaptor<ManageAssignmentUseCase.CreateAssignmentCommand> c = ArgumentCaptor.forClass(ManageAssignmentUseCase.CreateAssignmentCommand.class);
        verify(assignments).createAssignment(c.capture());
        assertEquals(start, c.getValue().startDatetime());
    }

    private String occupancyBody() {
        return "{\"fleetId\":\"" + fleet + "\",\"slots\":[{\"start\":\"2026-11-10T08:00:00\",\"end\":\"2026-11-10T17:00:00\"}]}";
    }

    @Test
    void occupancy_checksFleetThenListsBusyResources() {
        var busy = new com.yowyob.fleet.application.service.AssignmentOccupancyService.Busy(
                com.yowyob.fleet.application.service.AssignmentOccupancyService.Resource.DRIVER, driver,
                com.yowyob.fleet.application.service.AssignmentOccupancyService.Reason.ASSIGNMENT, vehicle, "DL-201-CC",
                start, start.plusHours(9), start);
        when(scope.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(occupancy.find(eq(fleet), any(), eq(null))).thenReturn(Flux.just(busy));

        client(TestAuth.manager(me)).post().uri("/api/v1/assignments/occupancy").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(occupancyBody())
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$[0].resourceId").isEqualTo(driver.toString())
                .jsonPath("$[0].reason").isEqualTo("ASSIGNMENT")
                .jsonPath("$[0].partnerLabel").isEqualTo("DL-201-CC");
        verify(scope).assertFleetAccess(me, fleet);
    }

    @Test
    void occupancy_foreignFleet_isForbiddenAndNotQueried() {
        when(scope.assertFleetAccess(me, fleet)).thenReturn(Mono.error(new AccessDeniedException("x")));
        client(TestAuth.manager(me)).post().uri("/api/v1/assignments/occupancy").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(occupancyBody())
                .exchange().expectStatus().isForbidden();
        verify(occupancy, never()).find(any(), any(), any());
    }

    @Test
    void create_foreignDriver_isForbiddenAndNotCreated() {
        Tracked<Assignment> created = Tracked.of(assignment(UUID.randomUUID(), driver));
        when(scope.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.error(new AccessDeniedException("foreign")));
        when(assignments.createAssignment(any())).thenReturn(created.mono());

        client(TestAuth.manager(me)).post().uri("/api/v1/assignments").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(createBody(null)).exchange().expectStatus().isForbidden();
        assertFalse(created.wasSubscribed());
        verify(access, never()).assertScheduleAccess(any(), any());
    }

    @Test
    void create_missingFields_isRejected() {
        client(TestAuth.manager(me)).post().uri("/api/v1/assignments").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}").exchange().expectStatus().isBadRequest();
    }

    @Test
    void listings_arePaginatedAndEnriched() {
        Assignment a = assignment(UUID.randomUUID(), driver);
        when(assignments.getAllByManager(me)).thenReturn(Flux.just(a, a, a));
        when(access.assertScheduleAccess(me, schedule)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(assignments.getAllBySchedule(schedule)).thenReturn(Flux.just(a));
        when(assignments.getByVehicle(vehicle)).thenReturn(Flux.just(a));
        when(assignments.getByDateRange(me, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30))).thenReturn(Flux.just(a));
        when(assignments.getConflicts(me)).thenReturn(Flux.empty());
        WebTestClient c = client(TestAuth.manager(me));

        c.get().uri("/api/v1/assignments?page=0&size=2").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.content.length()").isEqualTo(2)
                .jsonPath("$.content[0].tripCount").isEqualTo(2);
        c.get().uri("/api/v1/assignments/schedule/{s}", schedule).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/assignments/vehicle/{v}", vehicle).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/assignments/range?start=2026-11-01&end=2026-11-30").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/assignments/conflicts").exchange().expectStatus().isOk();
    }

    @Test
    void driverListings_hideDraftAssignments() {
        Assignment visible = assignment(UUID.randomUUID(), driver);
        Assignment draft = assignment(UUID.randomUUID(), driver);
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.empty());
        when(assignments.getByDriver(driver)).thenReturn(Flux.just(visible, draft));
        when(assignments.getByDriverToday(driver)).thenReturn(Flux.just(visible, draft));
        when(assignments.isVisibleToDriver(visible)).thenReturn(Mono.just(true));
        when(assignments.isVisibleToDriver(draft)).thenReturn(Mono.just(false));

        client(TestAuth.driver(me)).get().uri("/api/v1/assignments/driver/{d}", driver).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.content.length()").isEqualTo(1);
        client(TestAuth.driver(me)).get().uri("/api/v1/assignments/driver/{d}/today", driver).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.content.length()").isEqualTo(1);
        // Managers see drafts too.
        client(TestAuth.manager(me)).get().uri("/api/v1/assignments/driver/{d}", driver).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.content.length()").isEqualTo(2);
    }

    @Test
    void getByIdStatusShiftAndDelete_checkAccess() {
        UUID id = UUID.randomUUID();
        Assignment a = assignment(id, driver);
        when(access.assertAssignmentAccess(me, id)).thenReturn(Mono.empty());
        when(access.assertAssignmentManagement(me, id)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(any(), any())).thenReturn(Mono.empty());
        when(access.assertDriverAccess(any(), any())).thenReturn(Mono.empty());
        when(assignments.getById(id)).thenReturn(Mono.just(a));
        when(assignments.updateStatus(id, Assignment.Status.NO_SHOW, new BigDecimal("0"), "absent")).thenReturn(Mono.just(a));
        when(assignments.updateShift(eq(id), any())).thenReturn(Mono.just(a));
        when(assignments.delete(id, "dup")).thenReturn(Mono.empty());
        WebTestClient c = client(TestAuth.manager(me));

        c.get().uri("/api/v1/assignments/{id}", id).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.changeReason").isEqualTo("swap");
        c.patch().uri("/api/v1/assignments/{id}/status", id).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"status\":\"NO_SHOW\",\"actualKm\":0,\"reason\":\"absent\"}").exchange().expectStatus().isOk();
        c.patch().uri("/api/v1/assignments/{id}/status", id).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}").exchange().expectStatus().isBadRequest();
        c.patch().uri("/api/v1/assignments/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"vehicleId\":\"" + vehicle + "\",\"reason\":\"breakdown\"}").exchange().expectStatus().isOk();
        ArgumentCaptor<ManageAssignmentUseCase.ShiftChange> sc = ArgumentCaptor.forClass(ManageAssignmentUseCase.ShiftChange.class);
        verify(assignments).updateShift(eq(id), sc.capture());
        assertEquals(vehicle, sc.getValue().vehicleId());
        c.delete().uri("/api/v1/assignments/{id}?reason=dup", id).exchange().expectStatus().isNoContent();
        verify(assignments).delete(id, "dup");
    }

    @Test
    void availabilityAndWorkCheck() {
        LocalDateTime end = start.plusHours(8);
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.empty());
        when(scope.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(assignments.checkVehicleAvailability(vehicle, start, end, null)).thenReturn(Mono.just(true));
        when(assignments.checkDriverAvailability(driver, start, end, null)).thenReturn(Mono.just(false));
        when(workRules.check(fleet, driver, start, end, null)).thenReturn(Mono.just(List.of(new WorkTimeRules.Violation("MAX_SHIFT", "too long"))));
        when(workRules.limitsOfFleet(fleet)).thenReturn(Mono.just(WorkTimeRules.Limits.DEFAULT));
        WebTestClient c = client(TestAuth.manager(me));

        c.get().uri("/api/v1/assignments/vehicle/{v}/availability?start=2026-11-10T08:00:00&end=2026-11-10T16:00:00", vehicle)
                .exchange().expectStatus().isOk().expectBody(Boolean.class).isEqualTo(true);
        c.get().uri("/api/v1/assignments/driver/{d}/availability?start=2026-11-10T08:00:00&end=2026-11-10T16:00:00", driver)
                .exchange().expectStatus().isOk().expectBody(Boolean.class).isEqualTo(false);
        c.get().uri("/api/v1/assignments/work-check?fleetId={f}&driverId={d}&start=2026-11-10T08:00:00&end=2026-11-10T16:00:00", fleet, driver)
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.violations[0].code").isEqualTo("MAX_SHIFT").jsonPath("$.limits.maxShiftHours").isEqualTo(12.0);
    }

    @Test
    void bulk_createsAllDaysAfterAccessChecks() {
        when(scope.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.empty());
        when(planning.bulkCreate(any())).thenReturn(Mono.just(List.of(assignment(UUID.randomUUID(), driver), assignment(UUID.randomUUID(), driver))));
        String body = "{\"fleetId\":\"" + fleet + "\",\"vehicleId\":\"" + vehicle + "\",\"driverId\":\"" + driver + "\","
                + "\"dates\":[\"2026-11-10\",\"2026-11-11\"],\"startTime\":\"22:00:00\",\"endTime\":\"06:00:00\"}";
        client(TestAuth.manager(me)).post().uri("/api/v1/assignments/bulk").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body).exchange().expectStatus().isCreated().expectBody().jsonPath("$.length()").isEqualTo(2);
        ArgumentCaptor<PlanningToolsService.BulkCommand> c = ArgumentCaptor.forClass(PlanningToolsService.BulkCommand.class);
        verify(planning).bulkCreate(c.capture());
        assertEquals(LocalTime.of(22, 0), c.getValue().startTime());
        assertEquals(2, c.getValue().dates().size());

        client(TestAuth.manager(me)).post().uri("/api/v1/assignments/bulk").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"dates\":[]}").exchange().expectStatus().isBadRequest();
    }

    @Test
    void acknowledge_onlyByTheAssignedDriver() {
        UUID id = UUID.randomUUID();
        UUID local = UUID.randomUUID();
        when(scope.resolveLocalUserId(me)).thenReturn(Mono.just(local));
        when(workRules.acknowledge(local, null, id)).thenReturn(Mono.just(1L));

        when(assignments.getById(id)).thenReturn(Mono.just(assignment(id, local)));
        client(TestAuth.driver(me)).post().uri("/api/v1/assignments/{id}/acknowledge", id).exchange().expectStatus().isOk();
        verify(workRules).acknowledge(local, null, id);

        when(assignments.getById(id)).thenReturn(Mono.just(assignment(id, UUID.randomUUID())));
        client(TestAuth.driver(me)).post().uri("/api/v1/assignments/{id}/acknowledge", id).exchange().expectStatus().is4xxClientError();
    }
}
