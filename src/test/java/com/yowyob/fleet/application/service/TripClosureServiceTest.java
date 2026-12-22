package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.TripClosureService.ClosureView;
import com.yowyob.fleet.application.service.TripClosureService.Corrections;
import com.yowyob.fleet.application.service.TripClosureService.DeclareCommand;
import com.yowyob.fleet.application.service.TripReturnDeclarationStore.CorrectedValues;
import com.yowyob.fleet.application.service.TripReturnDeclarationStore.Declaration;
import com.yowyob.fleet.application.service.TripReturnDeclarationStore.DetailReturn;
import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.TripTracking.PositionPoint;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase.RegisterReturnCommand;
import com.yowyob.fleet.domain.ports.out.DistanceCalculatorPort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.ExternalGeofencePort;
import com.yowyob.fleet.domain.ports.out.TripPositionPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.*;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.*;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Two-step trip closure: the driver declares the return, the manager validates, corrects or sends it back. */
class TripClosureServiceTest {

    TripR2dbcRepository tripRepository = Reactive.mock(TripR2dbcRepository.class);
    TripDetailR2dbcRepository detailRepository = Reactive.mock(TripDetailR2dbcRepository.class);
    VehicleLocalR2dbcRepository vehicleRepository = Reactive.mock(VehicleLocalR2dbcRepository.class);
    OperationalParameterR2dbcRepository operationalRepo = Reactive.mock(OperationalParameterR2dbcRepository.class);
    FuelRechargeR2dbcRepository fuelRepo = Reactive.mock(FuelRechargeR2dbcRepository.class);
    DriverPersistencePort driverPersistence = Reactive.mock(DriverPersistencePort.class);
    TripPositionPersistencePort positions = Reactive.mock(TripPositionPersistencePort.class);
    TripStopService stopService = Reactive.mock(TripStopService.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    TripReturnDeclarationStore store = Reactive.mock(TripReturnDeclarationStore.class);
    TripClosureNotifier notifier = Reactive.mock(TripClosureNotifier.class);
    IntegrationEventRecorder events = mock(IntegrationEventRecorder.class, inv -> Mono.empty());
    FakeDb db = new FakeDb();
    TripClosureService service;

    final Map<UUID, TripEntity> trips = new HashMap<>();
    final Map<UUID, TripDetailEntity> details = new HashMap<>();
    final List<Declaration> declarations = new ArrayList<>();
    final UUID manager = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();
    final UUID driverId = UUID.randomUUID();
    VehicleLocalEntity vehicle;
    OperationalParameterEntity op;

    @BeforeEach
    void setUp() {
        service = new TripClosureService(tripRepository, detailRepository, vehicleRepository, operationalRepo, fuelRepo,
                driverPersistence, positions, stopService, accessScope, store, notifier, events, db.client);
        when(tripRepository.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(trips.get(inv.<UUID>getArgument(0))));
        when(tripRepository.save(any())).thenAnswer(inv -> {
            TripEntity t = inv.getArgument(0);
            trips.put(t.getId(), t);
            return Mono.just(t);
        });
        when(tripRepository.existsInProgressTripForVehicle(any(), any())).thenReturn(Mono.just(false));
        vehicle = new VehicleLocalEntity();
        vehicle.setId(vehicleId);
        vehicle.setFleetId(fleet);
        vehicle.setStatus("ON_TRIP");
        vehicle.setTankCapacity(new BigDecimal("80"));
        vehicle.setAverageFuelConsumption(new BigDecimal("10"));
        vehicle.setCurrentDriverId(driverId);
        when(vehicleRepository.findById(vehicleId)).thenAnswer(inv -> Mono.just(vehicle));
        when(vehicleRepository.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        op = new OperationalParameterEntity();
        op.setOdometerReading(new BigDecimal("1050"));
        when(operationalRepo.findByVehicleId(vehicleId)).thenAnswer(inv -> Mono.just(op));
        when(operationalRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(fuelRepo.sumQuantityByVehicleAndPeriod(any(), any(), any())).thenReturn(Mono.just(BigDecimal.ZERO));
        when(detailRepository.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(details.get(inv.<UUID>getArgument(0))));
        when(detailRepository.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(driverPersistence.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, fleet, "L", "ACTIVE", vehicleId, null, null)));
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.<UUID>getArgument(0)));
        when(store.findByTrip(any())).thenAnswer(inv -> Flux.fromIterable(List.copyOf(declarations)));
        when(store.findPending(any())).thenAnswer(inv -> Mono.justOrEmpty(declarations.stream()
                .filter(d -> "PENDING".equals(d.status())).findFirst()));
        when(store.insert(any())).thenAnswer(inv -> {
            declarations.add(0, inv.getArgument(0));
            return Mono.empty();
        });
        when(store.review(any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
            UUID id = inv.getArgument(0);
            for (int i = 0; i < declarations.size(); i++) {
                Declaration d = declarations.get(i);
                if (d.id().equals(id) && "PENDING".equals(d.status())) {
                    declarations.set(i, reviewed(d, inv.getArgument(1), inv.getArgument(3), inv.getArgument(4)));
                    return Mono.just(1L);
                }
            }
            return Mono.just(0L);
        });
    }

    private static Declaration reviewed(Declaration d, String status, String reason, CorrectedValues values) {
        return new Declaration(d.id(), d.tripId(), d.version(), d.declaredBy(), d.declaredAt(), d.returnedAt(),
                d.returnLocation(), d.returnLat(), d.returnLng(), d.returnKmIndex(), d.returnFuelIndex(),
                d.dashboardPhotoUrl(), d.notes(), d.detailReturns(), d.computedDistanceKm(), d.computedFuelConsumed(),
                d.gpsDistanceKm(), d.signals(), status, null, LocalDateTime.now(), reason, values, null);
    }

    private TripEntity trip(String status) {
        TripEntity t = new TripEntity();
        t.setId(UUID.randomUUID());
        t.setTripCode("TRJ-" + trips.size());
        t.setVehicleId(vehicleId);
        t.setDriverId(driverId);
        t.setFleetId(fleet);
        t.setStatus(status);
        t.setStartDate(LocalDate.now().minusDays(1));
        t.setStartTime(LocalTime.of(8, 0));
        t.setDepartureKmIndex(new BigDecimal("1000"));
        t.setDepartureFuelIndex(new BigDecimal("40"));
        t.setDriverVehicleLinked(true);
        trips.put(t.getId(), t);
        return t;
    }

    private DeclareCommand cmd(String km, String fuel, String photo) {
        return new DeclareCommand(null, "Dépôt", null, null, km == null ? null : new BigDecimal(km),
                fuel == null ? null : new BigDecimal(fuel), photo, "RAS", List.of());
    }

    private static void assertCode(Throwable e, String code) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(code, ((DomainException) e).getBusinessCode());
    }

    // ── Declaration ────────────────────────────────────────────────────

    @Test
    @DisplayName("Only the trip's driver declares, on a departed or arrived trip, with readings and a dashboard photo")
    void declare_guards() {
        TripEntity t = trip("ARRIVED");
        StepVerifier.create(service.declare(t.getId(), cmd("1100", "30", "/api/v1/files/p.jpg"), UUID.randomUUID()))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_602")).verify();
        StepVerifier.create(service.declare(t.getId(), cmd("1100", "30", " "), driverId))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_603")).verify();
        StepVerifier.create(service.declare(t.getId(), cmd(null, "30", "/api/v1/files/p.jpg"), driverId))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_611")).verify();
        StepVerifier.create(service.declare(t.getId(), cmd("990", "30", "/api/v1/files/p.jpg"), driverId))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_604")).verify();
        StepVerifier.create(service.declare(t.getId(), cmd("1020", "30", "/api/v1/files/p.jpg"), driverId))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_605")).verify();
        StepVerifier.create(service.declare(t.getId(), cmd("1100", "90", "/api/v1/files/p.jpg"), driverId))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_606")).verify();
        StepVerifier.create(service.declare(t.getId(), cmd("1100", "50", "/api/v1/files/p.jpg"), driverId))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_020")).verify();
        TripEntity scheduled = trip("SCHEDULED");
        StepVerifier.create(service.declare(scheduled.getId(), cmd("1100", "30", "/api/v1/files/p.jpg"), driverId))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_601")).verify();
        assertEquals("ARRIVED", t.getStatus());
        verify(store, never()).insert(any());
    }

    @Test
    @DisplayName("Declaring frees the vehicle and the driver, moves the odometer, closes open stops; figures wait for validation")
    void declare_success() {
        TripEntity t = trip("ARRIVED");
        TripDetailEntity line = new TripDetailEntity();
        line.setId(UUID.randomUUID());
        line.setTripId(t.getId());
        line.setQuantity(5);
        details.put(line.getId(), line);
        when(fuelRepo.sumQuantityByVehicleAndPeriod(any(), any(), any())).thenReturn(Mono.just(new BigDecimal("20")));
        LocalDateTime declaredAt = LocalDateTime.now().minusHours(1).withNano(0);
        DeclareCommand c = new DeclareCommand(declaredAt, "Dépôt", new BigDecimal("3.8"), new BigDecimal("11.5"),
                new BigDecimal("1180"), new BigDecimal("25"), "/api/v1/files/dash.jpg", null,
                List.of(new DetailReturn(line.getId(), 2)));

        StepVerifier.create(service.declare(t.getId(), c, driverId))
                .assertNext(view -> {
                    assertEquals("RETURN_DECLARED", view.tripStatus());
                    assertTrue(view.awaitingValidation());
                    assertEquals(new BigDecimal("180"), view.current().computedDistanceKm());
                    assertEquals(new BigDecimal("35"), view.current().computedFuelConsumed());
                    assertEquals(1, view.current().version());
                    assertEquals(new BigDecimal("19.4"), view.consumptionPer100());
                })
                .verifyComplete();
        assertEquals("RETURN_DECLARED", t.getStatus());
        assertEquals(declaredAt.toLocalDate(), t.getEndDate());
        assertEquals(declaredAt.toLocalTime(), t.getEndTime());
        assertEquals(new BigDecimal("1180"), t.getReturnKmIndex());
        assertNull(t.getComputedDistanceKm(), "statistics only count validated trips");
        assertNull(t.getReturnRegisteredAt());
        assertEquals("AVAILABLE", vehicle.getStatus());
        assertNull(vehicle.getCurrentDriverId());
        verify(driverPersistence).updateVehicleAssignment(driverId, null);
        assertFalse(t.isDriverVehicleLinked());
        assertEquals(new BigDecimal("1180"), op.getOdometerReading());
        assertEquals(2, line.getReturnQuantity());
        verify(stopService).closeRemaining(t.getId());
        verify(events).missionStatusChanged(t.getId(), "ARRIVED", "RETURN_DECLARED", null);
        verify(events).vehicleStatusChanged(vehicleId, "ON_TRIP", "AVAILABLE", "mission:" + t.getId());
        verify(notifier).declared(any(), eq(new BigDecimal("180")), argThat(s -> s.stream()
                .anyMatch(x -> "CONSUMPTION_HIGH".equals(x.code()))), eq(false), eq(driverId));
    }

    @Test
    @DisplayName("An immobilised vehicle stays immobilised; a second declaration waits for a correction request")
    void declare_immobilisedAndDuplicate() {
        TripEntity t = trip("DEPARTED");
        vehicle.setStatus("MAINTENANCE");
        StepVerifier.create(service.declare(t.getId(), cmd("1100", "30", "/api/v1/files/p.jpg"), driverId))
                .expectNextCount(1).verifyComplete();
        assertEquals("MAINTENANCE", vehicle.getStatus());
        StepVerifier.create(service.declare(t.getId(), cmd("1100", "30", "/api/v1/files/p.jpg"), driverId))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_610")).verify();
    }

    @Test
    @DisplayName("GPS track much longer than the declared distance is flagged")
    void declare_gpsSignal() {
        TripEntity t = trip("ARRIVED");
        Instant now = Instant.now();
        // About 111 km northwards.
        when(positions.track(eq(t.getId()), anyInt())).thenReturn(Flux.just(
                new PositionPoint(3.0, 11.5, null, now.minusSeconds(7200)), new PositionPoint(4.0, 11.5, null, now)));
        StepVerifier.create(service.declare(t.getId(), cmd("1060", "35", "/api/v1/files/p.jpg"), driverId))
                .assertNext(view -> {
                    assertEquals(111, view.current().gpsDistanceKm().intValue());
                    assertTrue(view.current().signals().stream().anyMatch(s -> "DISTANCE_BELOW_GPS".equals(s.code())));
                })
                .verifyComplete();
    }

    // ── Manager decision ───────────────────────────────────────────────

    private TripEntity declared() {
        TripEntity t = trip("ARRIVED");
        StepVerifier.create(service.declare(t.getId(), cmd("1100", "30", "/api/v1/files/p.jpg"), driverId))
                .expectNextCount(1).verifyComplete();
        clearInvocations(events, notifier);
        return t;
    }

    @Test
    @DisplayName("Validating as declared completes the trip with the declared figures")
    void validate_asDeclared() {
        TripEntity t = declared();
        UUID shift = UUID.randomUUID();
        t.setAssignmentId(shift);
        db.onUpdate("UPDATE fleet.assignments", 1);
        StepVerifier.create(service.validate(t.getId(), null, null, manager))
                .assertNext(view -> {
                    assertEquals("COMPLETED", view.tripStatus());
                    assertEquals("VALIDATED", view.current().status());
                    assertFalse(view.awaitingValidation());
                })
                .verifyComplete();
        assertEquals("COMPLETED", t.getStatus());
        assertEquals(new BigDecimal("100"), t.getComputedDistanceKm());
        assertEquals(new BigDecimal("10"), t.getComputedFuelConsumed());
        assertNotNull(t.getReturnRegisteredAt());
        assertNotNull(t.getDurationMinutes());
        assertEquals(shift, db.last("UPDATE fleet.assignments").bindings().get("id"));
        verify(events).missionStatusChanged(t.getId(), "RETURN_DECLARED", "COMPLETED", null);
        verify(notifier).validated(any(), eq(false), isNull(), eq(manager));
        StepVerifier.create(service.validate(t.getId(), null, null, manager))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_607")).verify();
    }

    @Test
    @DisplayName("Correcting needs a reason and a real change, keeps the declared values and readjusts the odometer")
    void validate_corrected() {
        TripEntity t = declared();
        assertEquals(new BigDecimal("1100"), op.getOdometerReading());
        Corrections lower = new Corrections(null, null, new BigDecimal("1080"), null, null);
        StepVerifier.create(service.validate(t.getId(), lower, " ", manager))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_608")).verify();
        StepVerifier.create(service.validate(t.getId(), new Corrections(null, null, new BigDecimal("1100"), null, null), "x", manager))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_613")).verify();
        StepVerifier.create(service.validate(t.getId(), new Corrections(null, null, new BigDecimal("990"), null, null), "x", manager))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_604")).verify();

        StepVerifier.create(service.validate(t.getId(), lower, "Photo : 1080 km", manager))
                .assertNext(view -> {
                    assertEquals("CORRECTED", view.current().status());
                    assertEquals(new BigDecimal("1100"), view.current().returnKmIndex(), "declared value kept");
                    assertEquals(new BigDecimal("1080"), view.current().correctedValues().returnKmIndex());
                    assertEquals(new BigDecimal("80"), view.current().correctedValues().computedDistanceKm());
                })
                .verifyComplete();
        assertEquals(new BigDecimal("80"), t.getComputedDistanceKm());
        assertEquals(new BigDecimal("1080"), t.getReturnKmIndex());
        assertEquals(new BigDecimal("1080"), op.getOdometerReading(), "the trip's reading was the last one");
        verify(notifier).validated(any(), eq(true), eq("Photo : 1080 km"), eq(manager));
    }

    @Test
    @DisplayName("A later reading is never moved back by a correction")
    void validate_corrected_laterReading() {
        TripEntity t = declared();
        op.setOdometerReading(new BigDecimal("1300"));
        StepVerifier.create(service.validate(t.getId(), new Corrections(null, null, new BigDecimal("1080"), null, null), "x", manager))
                .expectNextCount(1).verifyComplete();
        assertEquals(new BigDecimal("1300"), op.getOdometerReading());
    }

    @Test
    @DisplayName("A correction request keeps the trip waiting; the driver re-declares without freeing anything twice")
    void correctionRequest_thenRedeclare() {
        TripEntity t = declared();
        StepVerifier.create(service.requestCorrection(t.getId(), "", manager))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_608")).verify();
        StepVerifier.create(service.requestCorrection(t.getId(), "Photo illisible", manager))
                .assertNext(view -> {
                    assertEquals("RETURN_DECLARED", view.tripStatus());
                    assertTrue(view.correctionRequested());
                    assertFalse(view.awaitingValidation());
                })
                .verifyComplete();
        verify(notifier).correctionRequested(any(), eq("Photo illisible"), eq(manager));
        StepVerifier.create(service.validate(t.getId(), null, null, manager))
                .expectErrorSatisfies(e -> assertCode(e, "CLO_607")).verify();

        // Re-declaration below the odometer (which holds the first declaration) is allowed.
        StepVerifier.create(service.declare(t.getId(), cmd("1090", "30", "/api/v1/files/p2.jpg"), driverId))
                .assertNext(view -> {
                    assertEquals(2, view.current().version());
                    assertEquals(2, view.history().size());
                    assertTrue(view.awaitingValidation());
                })
                .verifyComplete();
        assertEquals(new BigDecimal("1090"), op.getOdometerReading());
        verify(stopService, times(1)).closeRemaining(t.getId());
        verify(events, never()).missionStatusChanged(any(), eq("RETURN_DECLARED"), eq("RETURN_DECLARED"), any());
        verify(notifier).declared(any(), any(), any(), eq(true), eq(driverId));
    }

    @Test
    @DisplayName("Reminders are sent once per claimed trip")
    void reminders() {
        TripEntity t = declared();
        when(store.claimReminders(any(), any())).thenReturn(Flux.just(t.getId()));
        StepVerifier.create(service.remindPendingValidations(LocalDateTime.now())).expectNext(1L).verifyComplete();
        ArgumentCaptor<LocalDateTime> limit = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(store).claimReminders(limit.capture(), any());
        assertTrue(limit.getValue().isBefore(LocalDateTime.now().minusHours(23)));
        verify(notifier).reminder(t);
    }

    @Test
    @DisplayName("Corrections merge line by line over the declared lines")
    void mergeReturns() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        List<DetailReturn> merged = TripClosureService.mergeReturns(
                List.of(new DetailReturn(a, 1), new DetailReturn(b, 2)), List.of(new DetailReturn(b, 0)));
        assertEquals(List.of(new DetailReturn(a, 1), new DetailReturn(b, 0)), merged);
        assertEquals(List.of(new DetailReturn(a, 1)), TripClosureService.mergeReturns(List.of(new DetailReturn(a, 1)), null));
    }

    // ── Existing manager path (/trips/return) and cancellation ────────

    private TripService tripService() {
        TripService ts = new TripService(tripRepository, detailRepository,
                Reactive.mock(TripMissionSubmissionR2dbcRepository.class), vehicleRepository, driverPersistence,
                operationalRepo, Reactive.mock(DistanceCalculatorPort.class), Reactive.mock(ExternalGeofencePort.class),
                db.client, accessScope, Reactive.mock(ResourceAvailabilityService.class), fuelRepo, stopService,
                Reactive.mock(TripNotifier.class), events, Reactive.mock(TripChecklistService.class));
        when(detailRepository.findAllByTripIdOrderBySortOrder(any())).thenReturn(Flux.empty());
        when(stopService.stopsOf(any())).thenReturn(Mono.just(List.of()));
        when(tripRepository.findByTripCode(any())).thenAnswer(inv -> Mono.justOrEmpty(trips.values().stream()
                .filter(x -> inv.getArgument(0).equals(x.getTripCode())).findFirst()));
        return ts;
    }

    @Test
    @DisplayName("A declared return can no longer be cancelled; the manager may still register the return himself")
    void tripService_returnDeclared() {
        TripEntity t = declared();
        TripService ts = tripService();
        StepVerifier.create(ts.cancelTrip(t.getId(), "x", manager))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_006")).verify();
        StepVerifier.create(ts.registerReturn(new RegisterReturnCommand(t.getTripCode(), LocalDate.now(),
                        LocalTime.of(0, 1), "Dépôt", null, null, new BigDecimal("1100"), new BigDecimal("30"), List.of()), manager))
                .assertNext(trip -> assertEquals(com.yowyob.fleet.domain.model.Trip.Status.COMPLETED, trip.getStatus()))
                .verifyComplete();
        verify(events).missionStatusChanged(t.getId(), "RETURN_DECLARED", "COMPLETED", null);
    }

    @Test
    @DisplayName("The driver keeps seeing his declared return as active trip until it is validated")
    void tripService_myActive() {
        TripEntity t = declared();
        when(tripRepository.findReturnDeclaredTripForDriver(driverId)).thenReturn(Mono.just(t));
        StepVerifier.create(tripService().getMyActiveTrip(driverId))
                .assertNext(trip -> assertEquals(com.yowyob.fleet.domain.model.Trip.Status.RETURN_DECLARED, trip.getStatus()))
                .verifyComplete();
    }

    @Test
    @DisplayName("The closure view is limited to the trip's driver and its fleet managers")
    void get_access() {
        TripEntity t = declared();
        UUID other = UUID.randomUUID();
        when(accessScope.assertTripFleetAccess(other, fleet)).thenReturn(Mono.error(new org.springframework.security.access.AccessDeniedException("no")));
        StepVerifier.create(service.get(t.getId(), other)).expectError(org.springframework.security.access.AccessDeniedException.class).verify();
        StepVerifier.create(service.get(t.getId(), driverId)).assertNext((ClosureView v) -> assertEquals(1, v.history().size())).verifyComplete();
    }
}
