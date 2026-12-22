package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.PlanningException;
import com.yowyob.fleet.domain.model.Assignment;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.Schedule;
import com.yowyob.fleet.domain.model.WorkTimeRules;
import com.yowyob.fleet.domain.ports.in.ManageAssignmentUseCase.CreateAssignmentCommand;
import com.yowyob.fleet.domain.ports.in.ManageAssignmentUseCase.ShiftChange;
import com.yowyob.fleet.domain.ports.out.AssignmentPersistencePort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.SchedulePersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Shifts (assignments) with the real work-time rules and notifications on an in-memory database. */
class AssignmentServiceTest {

    AssignmentPersistencePort assignments = Reactive.mock(AssignmentPersistencePort.class);
    VehicleLocalR2dbcRepository vehicleRepository = Reactive.mock(VehicleLocalR2dbcRepository.class);
    DriverPersistencePort drivers = Reactive.mock(DriverPersistencePort.class);
    SchedulePersistencePort schedules = Reactive.mock(SchedulePersistencePort.class);
    TripR2dbcRepository tripRepository = Reactive.mock(TripR2dbcRepository.class);
    ResourceAvailabilityService availability = Reactive.mock(ResourceAvailabilityService.class);
    FakeDb db = new FakeDb();
    WorkRulesService workRules = new WorkRulesService(db.client, new AppNotifier(db.client));
    AssignmentService service;

    final Map<UUID, Assignment> store = new HashMap<>();
    final UUID fleet = UUID.randomUUID();
    final UUID manager = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();
    final UUID driverId = UUID.randomUUID();
    final LocalDateTime start = LocalDate.now().plusDays(2).atTime(8, 0);
    final LocalDateTime end = start.plusHours(8);

    @BeforeEach
    void setUp() {
        service = new AssignmentService(assignments, vehicleRepository, drivers, schedules, tripRepository, availability,
                db.client, workRules);
        when(assignments.save(any())).thenAnswer(inv -> {
            Assignment a = inv.getArgument(0);
            if (a.getId() == null) a.setId(UUID.randomUUID());
            store.put(a.getId(), a);
            return Mono.just(a);
        });
        when(assignments.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(store.get(inv.<UUID>getArgument(0))));
        when(vehicleRepository.findById(vehicleId)).thenReturn(Mono.just(vehicle(vehicleId, fleet, "AVAILABLE")));
        when(drivers.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, fleet, "L", "ACTIVE", null, null, null)));
    }

    private VehicleLocalEntity vehicle(UUID id, UUID fleetId, String status) {
        VehicleLocalEntity v = new VehicleLocalEntity();
        v.setId(id);
        v.setFleetId(fleetId);
        v.setStatus(status);
        return v;
    }

    private CreateAssignmentCommand cmd(UUID schedule, LocalDateTime s, LocalDateTime e, String override) {
        return new CreateAssignmentCommand(schedule, null, vehicleId, driverId, s, e, "notes", override, null);
    }

    private Assignment existing(Assignment.Status status, UUID schedule) {
        Assignment a = new Assignment(UUID.randomUUID(), schedule, fleet, vehicleId, driverId, start, end, status, null, null, null);
        store.put(a.getId(), a);
        return a;
    }

    private Schedule schedule(Schedule.Status status) {
        return new Schedule(UUID.randomUUID(), fleet, manager, "Week", Schedule.PeriodType.WEEKLY, start.toLocalDate(),
                start.toLocalDate().plusDays(6), status, null, null, manager);
    }

    private static void assertCode(Throwable e, DomainException expected) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(expected.getBusinessCode(), ((DomainException) e).getBusinessCode());
    }

    // ── Creation ───────────────────────────────────────────────────────

    @Test
    @DisplayName("Creation refuses an invalid slot, an unknown, unavailable or foreign vehicle and an inactive driver")
    void create_guards() {
        StepVerifier.create(service.createAssignment(cmd(null, end, start, null)))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.invalidDates())).verify();
        when(vehicleRepository.findById(vehicleId)).thenReturn(Mono.empty());
        StepVerifier.create(service.createAssignment(cmd(null, start, end, null)))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.vehicleNotFound(vehicleId))).verify();
        when(vehicleRepository.findById(vehicleId)).thenReturn(Mono.just(vehicle(vehicleId, fleet, "MAINTENANCE")));
        StepVerifier.create(service.createAssignment(cmd(null, start, end, null)))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.vehicleNotAvailable(vehicleId, "MAINTENANCE"))).verify();
        when(vehicleRepository.findById(vehicleId)).thenReturn(Mono.just(vehicle(vehicleId, null, "AVAILABLE")));
        StepVerifier.create(service.createAssignment(cmd(null, start, end, null)))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.vehicleNotInFleet(vehicleId))).verify();
        when(vehicleRepository.findById(vehicleId)).thenReturn(Mono.just(vehicle(vehicleId, fleet, "AVAILABLE")));
        when(drivers.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, fleet, "L", "LEFT", null, null, null)));
        StepVerifier.create(service.createAssignment(cmd(null, start, end, null)))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.driverInactive(driverId))).verify();
        when(drivers.findById(driverId)).thenReturn(Mono.empty());
        StepVerifier.create(service.createAssignment(cmd(null, start, end, null)))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.driverNotFound(driverId))).verify();
    }

    @Test
    @DisplayName("The schedule must exist, not be archived and contain the shift in its fleet and period")
    void create_scheduleRules() {
        UUID unknown = UUID.randomUUID();
        StepVerifier.create(service.createAssignment(cmd(unknown, start, end, null)))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.scheduleNotFound(unknown))).verify();
        Schedule archived = schedule(Schedule.Status.ARCHIVED);
        when(schedules.findById(archived.getId())).thenReturn(Mono.just(archived));
        StepVerifier.create(service.createAssignment(cmd(archived.getId(), start, end, null)))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.scheduleArchived(archived.getId()))).verify();
        Schedule draft = schedule(Schedule.Status.DRAFT);
        when(schedules.findById(draft.getId())).thenReturn(Mono.just(draft));
        StepVerifier.create(service.createAssignment(cmd(draft.getId(), start.plusDays(10), end.plusDays(10), null)))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.scheduleMismatch())).verify();
    }

    @Test
    @DisplayName("A shift over the work-time limits needs an override reason, which is then recorded")
    void create_workRules() {
        LocalDateTime longEnd = start.plusHours(14);
        StepVerifier.create(service.createAssignment(cmd(null, start, longEnd, null)))
                .expectErrorSatisfies(e -> assertEquals(PlanningException.workRulesExceeded("x").getBusinessCode(),
                        ((DomainException) e).getBusinessCode()))
                .verify();
        StepVerifier.create(service.createAssignment(cmd(null, start, longEnd, " urgent delivery ")))
                .expectNextCount(1).verifyComplete();
        assertEquals("urgent delivery", db.last("SET work_rule_override").bindings().get("o"));
    }

    @Test
    @DisplayName("A visible new shift is traced and notified to the driver; a draft one stays silent")
    void create_notifications() {
        StepVerifier.create(service.createAssignment(cmd(null, start, end, null)))
                .assertNext(a -> {
                    assertEquals(Assignment.Status.PENDING, a.getStatus());
                    assertEquals(fleet, a.getFleetId());
                })
                .verifyComplete();
        assertEquals("Poste ajouté", db.last("SET change_reason = :r, changed_at").bindings().get("r"));
        assertEquals("Nouveau poste", db.last("INSERT INTO fleet.notifications").bindings().get("title"));
        verify(availability).assertAssignmentSlotFree(vehicleId, driverId, start, end, null);

        int before = db.count("INSERT INTO fleet.notifications");
        Schedule draft = schedule(Schedule.Status.DRAFT);
        when(schedules.findById(draft.getId())).thenReturn(Mono.just(draft));
        db.on("SELECT status FROM fleet.schedules", row("status", "DRAFT"));
        StepVerifier.create(service.createAssignment(cmd(draft.getId(), start, end, null))).expectNextCount(1).verifyComplete();
        assertEquals(before, db.count("INSERT INTO fleet.notifications"));
    }

    // ── Reads ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("Reads delegate to persistence and conflicts include vehicle or driver overlaps")
    void reads() {
        Assignment a = existing(Assignment.Status.PENDING, null);
        Assignment b = existing(Assignment.Status.PENDING, null);
        Assignment done = existing(Assignment.Status.COMPLETED, null);
        when(assignments.findAllByManagerId(manager)).thenReturn(Flux.just(a, b, done));
        when(assignments.findAllByScheduleId(any())).thenReturn(Flux.just(a));
        when(assignments.findByVehicleId(vehicleId)).thenReturn(Flux.just(a));
        when(assignments.findByDriverId(driverId)).thenReturn(Flux.just(a));
        when(assignments.findByDriverIdAndDate(eq(driverId), any())).thenReturn(Flux.just(a));
        when(assignments.findByDateRange(any(), any(), any())).thenReturn(Flux.just(a));
        when(assignments.findConflictingByVehicle(eq(vehicleId), any(), any(), eq(a.getId()))).thenReturn(Flux.just(b));
        when(assignments.findConflictingByDriver(eq(driverId), any(), any(), eq(b.getId()))).thenReturn(Flux.just(a));
        StepVerifier.create(service.getById(a.getId())).expectNext(a).verifyComplete();
        StepVerifier.create(service.getById(UUID.randomUUID())).expectError(PlanningException.class).verify();
        StepVerifier.create(service.getAllByManager(manager)).expectNextCount(3).verifyComplete();
        StepVerifier.create(service.getAllBySchedule(UUID.randomUUID())).expectNext(a).verifyComplete();
        StepVerifier.create(service.getByVehicle(vehicleId)).expectNext(a).verifyComplete();
        StepVerifier.create(service.getByDriver(driverId)).expectNext(a).verifyComplete();
        StepVerifier.create(service.getByDriverToday(driverId)).expectNext(a).verifyComplete();
        StepVerifier.create(service.getByDateRange(manager, LocalDate.now(), LocalDate.now())).expectNext(a).verifyComplete();
        StepVerifier.create(service.getConflicts(manager)).expectNext(a, b).verifyComplete();
    }

    @Test
    @DisplayName("Availability considers both shifts and trips on the slot")
    void availability() {
        when(tripRepository.existsOverlappingTripForVehicle(any(), any(), any(), any(), any())).thenReturn(Mono.just(false));
        when(tripRepository.existsOverlappingTripForDriver(any(), any(), any(), any(), any())).thenReturn(Mono.just(true));
        StepVerifier.create(service.checkVehicleAvailability(vehicleId, start, end, null)).expectNext(true).verifyComplete();
        StepVerifier.create(service.checkDriverAvailability(driverId, start, end, null)).expectNext(false).verifyComplete();
        when(assignments.findConflictingByVehicle(any(), any(), any(), any())).thenReturn(Flux.just(existing(Assignment.Status.PENDING, null)));
        StepVerifier.create(service.checkVehicleAvailability(vehicleId, start, end, null)).expectNext(false).verifyComplete();
    }

    @Test
    @DisplayName("Visibility: shifts outside a schedule or in a published one are visible to the driver")
    void visibility() {
        StepVerifier.create(service.isVisibleToDriver(existing(Assignment.Status.PENDING, null))).expectNext(true).verifyComplete();
        Schedule draft = schedule(Schedule.Status.DRAFT);
        when(schedules.findById(draft.getId())).thenReturn(Mono.just(draft));
        StepVerifier.create(service.isVisibleToDriver(existing(Assignment.Status.PENDING, draft.getId()))).expectNext(false).verifyComplete();
        db.on("SELECT COUNT(*) AS n FROM fleet.trips", row("n", 3L));
        StepVerifier.create(service.countLinkedTrips(UUID.randomUUID())).expectNext(3L).verifyComplete();
    }

    // ── Status changes ─────────────────────────────────────────────────

    @Test
    @DisplayName("Only CANCELLED and NO_SHOW can be set manually, never with a trip in progress")
    void updateStatus_guards() {
        StepVerifier.create(service.updateStatus(UUID.randomUUID(), Assignment.Status.COMPLETED, null, null))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.manualStatusNotAllowed("x"))).verify();
        StepVerifier.create(service.updateStatus(UUID.randomUUID(), Assignment.Status.CANCELLED, null, null))
                .expectError(PlanningException.class).verify();
        Assignment a = existing(Assignment.Status.PENDING, null);
        db.on("SELECT COUNT(*) AS n FROM fleet.trips", row("n", 1L));
        StepVerifier.create(service.updateStatus(a.getId(), Assignment.Status.NO_SHOW, null, null))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.shiftHasTripInProgress(a.getId()))).verify();
        db.on("SELECT COUNT(*) AS n FROM fleet.trips", row("n", 0L));
        Assignment done = existing(Assignment.Status.COMPLETED, null);
        StepVerifier.create(service.updateStatus(done.getId(), Assignment.Status.CANCELLED, null, null))
                .expectError(PlanningException.class).verify();
    }

    @Test
    @DisplayName("Cancelling a published shift requires a reason, detaches planned trips and notifies the driver")
    void updateStatus_cancel() {
        Schedule published = schedule(Schedule.Status.PUBLISHED);
        Assignment a = existing(Assignment.Status.PENDING, published.getId());
        db.on("SELECT status FROM fleet.schedules", row("status", "PUBLISHED"));
        StepVerifier.create(service.updateStatus(a.getId(), Assignment.Status.CANCELLED, null, " "))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.changeReasonRequired())).verify();
        StepVerifier.create(service.updateStatus(a.getId(), Assignment.Status.CANCELLED, null, "truck down"))
                .assertNext(x -> assertEquals(Assignment.Status.CANCELLED, x.getStatus())).verifyComplete();
        assertTrue(db.ran("UPDATE fleet.trips SET assignment_id = NULL"));
        assertEquals("truck down", db.last("SET cancel_reason").bindings().get("r"));
        assertTrue(db.last("INSERT INTO fleet.notifications").bindings().get("message").toString().endsWith(" : truck down"));
    }

    @Test
    @DisplayName("Marking a no-show records it and warns the driver")
    void updateStatus_noShow() {
        Assignment a = existing(Assignment.Status.PENDING, null);
        StepVerifier.create(service.updateStatus(a.getId(), Assignment.Status.NO_SHOW, BigDecimal.ZERO, null))
                .assertNext(x -> assertEquals(Assignment.Status.NO_SHOW, x.getStatus())).verifyComplete();
        assertTrue(db.ran("SET no_show_notified_at"));
        assertEquals("Absence au poste", db.last("INSERT INTO fleet.notifications").bindings().get("title"));
    }

    // ── Shift changes ──────────────────────────────────────────────────

    @Test
    @DisplayName("Only a pending shift can change, with a valid slot; an unchanged shift is returned as is")
    void updateShift_guards() {
        Assignment started = existing(Assignment.Status.IN_PROGRESS, null);
        StepVerifier.create(service.updateShift(started.getId(), new ShiftChange(null, null, null, null, null, null)))
                .expectError(PlanningException.class).verify();
        Assignment a = existing(Assignment.Status.PENDING, null);
        StepVerifier.create(service.updateShift(a.getId(), new ShiftChange(null, null, end, start, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.invalidDates())).verify();
        StepVerifier.create(service.updateShift(a.getId(), new ShiftChange(null, null, null, null, null, null)))
                .expectNext(a).verifyComplete();
        UUID foreignVehicle = UUID.randomUUID();
        when(vehicleRepository.findById(foreignVehicle)).thenReturn(Mono.just(vehicle(foreignVehicle, UUID.randomUUID(), "AVAILABLE")));
        StepVerifier.create(service.updateShift(a.getId(), new ShiftChange(foreignVehicle, null, null, null, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.vehicleNotInFleet(foreignVehicle))).verify();
        StepVerifier.create(service.updateShift(UUID.randomUUID(), new ShiftChange(null, null, null, null, null, null)))
                .expectError(PlanningException.class).verify();
    }

    @Test
    @DisplayName("Reassigning a shift to another driver tells the former driver and the new one")
    void updateShift_newDriver() {
        UUID other = UUID.randomUUID();
        when(drivers.findById(other)).thenReturn(Mono.just(new Driver(other, fleet, "L2", "ACTIVE", null, null, null)));
        Assignment a = existing(Assignment.Status.PENDING, null);
        StepVerifier.create(service.updateShift(a.getId(), new ShiftChange(null, other, null, null, "sick", null)))
                .assertNext(x -> assertEquals(other, x.getDriverId())).verifyComplete();
        assertEquals(2, db.count("INSERT INTO fleet.notifications"));
        assertEquals("sick", db.last("SET change_reason = :r, changed_at").bindings().get("r"));
    }

    @Test
    @DisplayName("New hours or vehicle are summarised to the same driver")
    void updateShift_modified() {
        UUID otherVehicle = UUID.randomUUID();
        when(vehicleRepository.findById(otherVehicle)).thenReturn(Mono.just(vehicle(otherVehicle, fleet, "ON_TRIP")));
        Assignment a = existing(Assignment.Status.PENDING, null);
        StepVerifier.create(service.updateShift(a.getId(), new ShiftChange(otherVehicle, null, start.plusHours(1), end.plusHours(1), null, null)))
                .expectNextCount(1).verifyComplete();
        String message = db.last("INSERT INTO fleet.notifications").bindings().get("message").toString();
        assertTrue(message.contains("changement de véhicule"));
        assertTrue(message.endsWith("."));
        assertEquals("Poste modifié", db.last("SET change_reason = :r, changed_at").bindings().get("r"));
    }

    // ── Deletion ───────────────────────────────────────────────────────

    @Test
    @DisplayName("Started or completed shifts cannot be deleted; a pending visible one is deleted and notified")
    void delete() {
        Assignment started = existing(Assignment.Status.IN_PROGRESS, null);
        StepVerifier.create(service.delete(started.getId(), null))
                .expectErrorSatisfies(e -> assertCode(e, PlanningException.assignmentNotDeletable(started.getId()))).verify();
        StepVerifier.create(service.delete(UUID.randomUUID(), null)).expectError(PlanningException.class).verify();
        Assignment a = existing(Assignment.Status.PENDING, null);
        StepVerifier.create(service.delete(a.getId(), null)).verifyComplete();
        verify(assignments).deleteById(a.getId());
        assertEquals("Poste supprimé", db.last("INSERT INTO fleet.notifications").bindings().get("title"));
    }

    @Test
    @DisplayName("Suffix shows the reason or ends the sentence")
    void suffix() {
        assertEquals(" : late", AssignmentService.suffix(" late "));
        assertEquals(".", AssignmentService.suffix("  "));
        assertEquals(".", AssignmentService.suffix(null));
    }

    // ── Work rules service ─────────────────────────────────────────────

    @Test
    @DisplayName("Work-time limits are validated before update and read back from the company")
    void workRules_limits() {
        UUID company = UUID.randomUUID();
        StepVerifier.create(workRules.updateLimits(company, new WorkTimeRules.Limits(30, 11, 60, 6)))
                .expectError(PlanningException.class).verify();
        db.on("SELECT max_shift_hours", row("max_shift_hours", new BigDecimal("10"), "min_rest_hours", new BigDecimal("9"),
                "max_weekly_hours", new BigDecimal("48"), "max_consecutive_days", 5));
        StepVerifier.create(workRules.updateLimits(company, new WorkTimeRules.Limits(10, 9, 48, 5)))
                .expectNext(new WorkTimeRules.Limits(10, 9, 48, 5)).verifyComplete();
        db.on("SELECT company_id FROM fleet.fleets", row("company_id", company));
        StepVerifier.create(workRules.limitsOfFleet(fleet)).expectNext(new WorkTimeRules.Limits(10, 9, 48, 5)).verifyComplete();
    }

    @Test
    @DisplayName("Rest time between an existing shift and a new one is checked; changes only flag new violations")
    void workRules_checkAndChange() {
        db.on("SELECT start_datetime AS s", row("s", start.minusHours(10), "e", start.minusHours(4)));
        StepVerifier.create(workRules.check(fleet, driverId, start, end, null))
                .assertNext(v -> assertFalse(v.isEmpty())).verifyComplete();
        StepVerifier.create(workRules.enforceChange(fleet, driverId, start, end, UUID.randomUUID(), null, driverId, start, end))
                .expectNext("").verifyComplete();
        StepVerifier.create(workRules.enforceChange(fleet, driverId, start, end, UUID.randomUUID(), " ok ", UUID.randomUUID(), start, end))
                .expectNext("ok").verifyComplete();
        StepVerifier.create(workRules.enforceChange(fleet, driverId, start, end, UUID.randomUUID(), null, UUID.randomUUID(), start, end))
                .expectError(PlanningException.class).verify();
    }

    @Test
    @DisplayName("Acknowledgement summary, extras, acknowledgement and drivers of a schedule")
    void workRules_tracking() {
        UUID scheduleId = UUID.randomUUID();
        db.on("COUNT(acknowledged_at)", row("n", 4L, "acked", 3L, "changed", 1L));
        StepVerifier.create(workRules.ackSummary(scheduleId)).expectNext(new WorkRulesService.AckSummary(4, 3, 1)).verifyComplete();
        StepVerifier.create(workRules.extras(UUID.randomUUID()))
                .assertNext(x -> assertNull(x.changeReason())).verifyComplete();
        db.onUpdate("SET acknowledged_at = :now", 2);
        StepVerifier.create(workRules.acknowledge(driverId, scheduleId, null)).expectNext(2L).verifyComplete();
        assertTrue(db.last("SET acknowledged_at = :now").sql().contains("a.schedule_id = :target"));
        StepVerifier.create(workRules.acknowledge(driverId, null, UUID.randomUUID())).expectNext(2L).verifyComplete();
        db.on("SELECT DISTINCT driver_id", row("driver_id", driverId));
        StepVerifier.create(workRules.driversOfSchedule(scheduleId)).expectNext(driverId).verifyComplete();
        StepVerifier.create(workRules.notifyDriver(driverId, "t", "m", scheduleId, null)).verifyComplete();
        StepVerifier.create(workRules.isPublished(null)).expectNext(false).verifyComplete();
        StepVerifier.create(workRules.recordCancel(UUID.randomUUID(), " ")).verifyComplete();
        StepVerifier.create(workRules.recordOverride(UUID.randomUUID(), null)).verifyComplete();
    }
}
