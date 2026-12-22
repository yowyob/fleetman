package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.Assignment;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.ports.out.AssignmentPersistencePort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DriverAbsenceEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverAbsenceR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Dated driver absences: leave, sick leave and suspension. */
class DriverAbsenceServiceTest {

    DriverAbsenceR2dbcRepository absences = Reactive.mock(DriverAbsenceR2dbcRepository.class);
    DriverPersistencePort drivers = Reactive.mock(DriverPersistencePort.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    TripR2dbcRepository trips = Reactive.mock(TripR2dbcRepository.class);
    AssignmentPersistencePort assignments = Reactive.mock(AssignmentPersistencePort.class);
    FakeDb db = new FakeDb();
    DriverAbsenceService service = new DriverAbsenceService(absences, drivers, accessScope, trips, assignments,
            new AppNotifier(db.client));

    final UUID manager = UUID.randomUUID();
    final UUID driverId = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final LocalDate monday = LocalDate.now().plusDays(7);

    @BeforeEach
    void setUp() {
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(drivers.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, fleet, "L", "ACTIVE", null, null, null)));
        when(trips.existsOverlappingTripForDriver(any(), any(), any(), any(), any())).thenReturn(Mono.just(false));
        when(absences.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
    }

    private DriverAbsenceService.DeclareAbsenceCommand cmd(String type, LocalDate start, LocalDate end, String reason) {
        return new DriverAbsenceService.DeclareAbsenceCommand(type, start, end, reason);
    }

    private static void assertCode(Throwable e, String code) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(code, ((DomainException) e).getBusinessCode());
    }

    private DriverAbsenceEntity entity(String type, LocalDate start, LocalDate end) {
        DriverAbsenceEntity e = new DriverAbsenceEntity(UUID.randomUUID(), driverId, type, start, end, "r", manager,
                Instant.now(), null, null, false);
        when(absences.findById(e.getId())).thenReturn(Mono.just(e));
        return e;
    }

    @Test
    @DisplayName("Declaration input rules: known type, start date, end date except for suspensions, reason for suspensions")
    void declare_validation() {
        StepVerifier.create(service.declare(driverId, cmd("HOLIDAY", monday, monday, null), manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_014")).verify();
        StepVerifier.create(service.declare(driverId, cmd("LEAVE", null, monday, null), manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_014")).verify();
        StepVerifier.create(service.declare(driverId, cmd("LEAVE", monday, null, null), manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_014")).verify();
        StepVerifier.create(service.declare(driverId, cmd("LEAVE", monday, monday.minusDays(1), null), manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_014")).verify();
        StepVerifier.create(service.declare(driverId, cmd("suspension", monday, null, " "), manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_014")).verify();
    }

    @Test
    @DisplayName("A departed driver, an overlapping absence or a planned commitment block the declaration")
    void declare_conflicts() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, fleet, "L", "LEFT", null, null, null)));
        StepVerifier.create(service.declare(driverId, cmd("LEAVE", monday, monday, null), manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_016")).verify();
        when(drivers.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, fleet, "L", "ACTIVE", null, null, null)));
        DriverAbsenceEntity existing = entity("LEAVE", monday, monday);
        when(absences.findOverlapping(eq(driverId), any(), any())).thenReturn(Flux.just(existing));
        StepVerifier.create(service.declare(driverId, cmd("LEAVE", monday, monday, null), manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_015")).verify();
        when(absences.findOverlapping(eq(driverId), any(), any())).thenReturn(Flux.empty());
        when(assignments.findConflictingByDriver(eq(driverId), any(), any(), isNull())).thenReturn(Flux.just(
                new Assignment(UUID.randomUUID(), null, fleet, UUID.randomUUID(), driverId, monday.atTime(8, 0), monday.atTime(16, 0),
                        null, null, null, null)));
        StepVerifier.create(service.declare(driverId, cmd("SICK_LEAVE", monday, monday.plusDays(2), null), manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_013")).verify();
        when(trips.existsOverlappingTripForDriver(any(), any(), any(), any(), any())).thenReturn(Mono.just(true));
        StepVerifier.create(service.declare(driverId, cmd("SICK_LEAVE", monday, monday.plusDays(2), null), manager))
                .expectErrorSatisfies(e -> assertCode(e, "DRV_013")).verify();
        when(drivers.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, null, "L", "ACTIVE", null, null, null)));
        StepVerifier.create(service.declare(driverId, cmd("LEAVE", monday, monday, null), manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_008")).verify();
    }

    @Test
    @DisplayName("A valid leave is saved and the driver is told about the period")
    void declare_success() {
        StepVerifier.create(service.declare(driverId, cmd(" leave ", monday, monday.plusDays(4), " family "), manager))
                .assertNext(a -> {
                    assertEquals("LEAVE", a.type());
                    assertEquals("family", a.reason());
                })
                .verifyComplete();
        String message = db.last("INSERT INTO fleet.notifications").bindings().get("message").toString();
        assertTrue(message.contains("congé du "));
        StepVerifier.create(service.declare(driverId, cmd("SUSPENSION", monday, null, "audit"), manager, false))
                .assertNext(a -> assertNull(a.endDate())).verifyComplete();
        assertEquals(1, db.count("INSERT INTO fleet.notifications"), "absences from a driver request are not notified twice");
    }

    @Test
    @DisplayName("Cancelling and ending an absence notify the driver; ending cannot extend the absence")
    void cancelAndEnd() {
        DriverAbsenceEntity leave = entity("LEAVE", monday, monday.plusDays(4));
        StepVerifier.create(service.end(driverId, leave.getId(), null, manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_014")).verify();
        StepVerifier.create(service.end(driverId, leave.getId(), monday.minusDays(1), manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_014")).verify();
        StepVerifier.create(service.end(driverId, leave.getId(), monday.plusDays(9), manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_014")).verify();
        StepVerifier.create(service.end(driverId, leave.getId(), monday.plusDays(1), manager))
                .assertNext(a -> assertEquals(monday.plusDays(1), a.endDate())).verifyComplete();
        assertEquals("Fin d'absence avancée", db.last("INSERT INTO fleet.notifications").bindings().get("title"));
        DriverAbsenceEntity suspension = entity("SUSPENSION", monday, null);
        StepVerifier.create(service.end(driverId, suspension.getId(), monday.plusDays(3), manager)).expectNextCount(1).verifyComplete();
        assertEquals("Suspension levée", db.last("INSERT INTO fleet.notifications").bindings().get("title"));
        StepVerifier.create(service.cancel(driverId, leave.getId(), manager))
                .assertNext(a -> assertTrue(a.isCancelled())).verifyComplete();
        StepVerifier.create(service.cancel(driverId, leave.getId(), manager)).expectErrorSatisfies(e -> assertCode(e, "DRV_014")).verify();
    }

    @Test
    @DisplayName("The driver reads his own absences; others need fleet access; open absences are grouped by driver")
    void reads() {
        DriverAbsenceEntity leave = entity("LEAVE", monday, monday);
        when(absences.findByDriverId(driverId)).thenReturn(Flux.just(leave));
        StepVerifier.create(service.list(driverId, driverId)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.list(driverId, manager)).expectNextCount(1).verifyComplete();
        verify(accessScope).assertFleetAccess(manager, fleet);
        when(absences.findOpenForDrivers(any(), any())).thenReturn(Flux.just(leave));
        StepVerifier.create(service.openAbsencesByDriver(List.of(driverId), LocalDate.now()))
                .assertNext(m -> assertEquals(1, m.get(driverId).size())).verifyComplete();
        StepVerifier.create(service.openAbsencesByDriver(List.of(), LocalDate.now())).expectNext(java.util.Map.of()).verifyComplete();
        assertEquals("arrêt maladie", DriverAbsenceService.typeLabel("SICK_LEAVE"));
        assertEquals("absence", DriverAbsenceService.typeLabel(null));
        assertTrue(DriverAbsenceService.period(monday, monday).startsWith("le "));
        assertTrue(DriverAbsenceService.period(monday, null).endsWith("(sans date de fin)"));
    }
}
