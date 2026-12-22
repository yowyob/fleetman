package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.MissionChange;
import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.VehicleChange;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.Trip;
import com.yowyob.fleet.domain.model.TripStopRules;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase.*;
import com.yowyob.fleet.domain.ports.out.DistanceCalculatorPort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.ExternalGeofencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.*;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.*;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Trip life cycle: planning, departure, arrival, return, changes, cancellation and mission complements. */
class TripServiceLifecycleTest {

    /** Événements des applications clientes : simulés (réponse vide), vérifiés par les tests dédiés. */
    private final com.yowyob.fleet.application.service.integration.IntegrationEventRecorder events = org.mockito.Mockito.mock(com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.class, inv -> reactor.core.publisher.Mono.empty());


    TripR2dbcRepository tripRepository = Reactive.mock(TripR2dbcRepository.class);
    TripDetailR2dbcRepository detailRepository = Reactive.mock(TripDetailR2dbcRepository.class);
    TripMissionSubmissionR2dbcRepository submissionRepository = Reactive.mock(TripMissionSubmissionR2dbcRepository.class);
    VehicleLocalR2dbcRepository vehicleRepository = Reactive.mock(VehicleLocalR2dbcRepository.class);
    DriverPersistencePort driverPersistence = Reactive.mock(DriverPersistencePort.class);
    OperationalParameterR2dbcRepository operationalRepo = Reactive.mock(OperationalParameterR2dbcRepository.class);
    DistanceCalculatorPort distanceCalculator = Reactive.mock(DistanceCalculatorPort.class);
    ExternalGeofencePort geofenceApi = Reactive.mock(ExternalGeofencePort.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    ResourceAvailabilityService availability = Reactive.mock(ResourceAvailabilityService.class);
    FuelRechargeR2dbcRepository fuelRepo = Reactive.mock(FuelRechargeR2dbcRepository.class);
    TripStopService stopService = Reactive.mock(TripStopService.class);
    TripNotifier notifier = Reactive.mock(TripNotifier.class);
    /** Check-list avant départ : garde neutre (départ permis), testée dans TripChecklistServiceTest. */
    TripChecklistService checklistGate = Reactive.mock(TripChecklistService.class);
    FakeDb db = new FakeDb();
    TripService service;

    final Map<UUID, TripEntity> trips = new HashMap<>();
    final Map<UUID, VehicleLocalEntity> vehicles = new HashMap<>();
    final Map<UUID, TripDetailEntity> details = new HashMap<>();
    final UUID manager = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();
    final UUID driverId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new TripService(tripRepository, detailRepository, submissionRepository, vehicleRepository,
                driverPersistence, operationalRepo, distanceCalculator, geofenceApi, db.client, accessScope,
                availability, fuelRepo, stopService, notifier, events, checklistGate);
        when(tripRepository.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(trips.get(inv.<UUID>getArgument(0))));
        when(tripRepository.save(any())).thenAnswer(inv -> {
            TripEntity t = inv.getArgument(0);
            trips.put(t.getId(), t);
            return Mono.just(t);
        });
        when(tripRepository.deleteById(any(UUID.class))).thenAnswer(inv -> {
            trips.remove(inv.<UUID>getArgument(0));
            return Mono.empty();
        });
        when(tripRepository.findByTripCode(any())).thenAnswer(inv -> Mono.justOrEmpty(trips.values().stream()
                .filter(t -> inv.getArgument(0).equals(t.getTripCode())).findFirst()));
        when(vehicleRepository.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(vehicles.get(inv.<UUID>getArgument(0))));
        when(vehicleRepository.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(detailRepository.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(details.get(inv.<UUID>getArgument(0))));
        when(detailRepository.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(detailRepository.findAllByTripIdOrderBySortOrder(any())).thenReturn(Flux.empty());
        when(submissionRepository.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(operationalRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(stopService.stopsOf(any())).thenReturn(Mono.just(List.of()));
        when(detailRepository.findAllByTripIdInOrderBySortOrder(any())).thenReturn(Flux.empty());
        when(stopService.stopsOfTrips(any())).thenReturn(Mono.just(java.util.Map.of()));
        when(tripRepository.existsInProgressTripForVehicle(any(), any())).thenReturn(Mono.just(false));
        when(tripRepository.existsInProgressTripForDriver(any(), any())).thenReturn(Mono.just(false));
        when(driverPersistence.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, fleet, "L", "ACTIVE", null, null, null)));
        when(driverPersistence.findByAssignedVehicleId(any())).thenReturn(Mono.empty());
        vehicles.put(vehicleId, vehicle(vehicleId, "AVAILABLE"));
    }

    private VehicleLocalEntity vehicle(UUID id, String status) {
        VehicleLocalEntity v = new VehicleLocalEntity();
        v.setId(id);
        v.setFleetId(fleet);
        v.setStatus(status);
        v.setLicensePlate("LT 1");
        v.setTankCapacity(new BigDecimal("80"));
        return v;
    }

    private TripEntity trip(String status) {
        TripEntity t = new TripEntity();
        t.setId(UUID.randomUUID());
        t.setTripCode("TRJ-" + trips.size());
        t.setVehicleId(vehicleId);
        t.setDriverId(driverId);
        t.setFleetId(fleet);
        t.setStatus(status);
        t.setStartDate(LocalDate.of(2026, 11, 1));
        t.setStartTime(LocalTime.of(8, 0));
        t.setScheduledReturnDatetime(LocalDateTime.now().plusHours(4));
        t.setDepartureKmIndex(new BigDecimal("1000"));
        t.setDepartureFuelIndex(new BigDecimal("40"));
        t.setDestinationLocation("Client");
        trips.put(t.getId(), t);
        return t;
    }

    private static void assertCode(Throwable e, String code) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(code, ((DomainException) e).getBusinessCode());
    }

    // ── Fuel computation ───────────────────────────────────────────────

    @Test
    @DisplayName("Fuel consumed = departure + refuels - return; impossible returns are refused")
    void computeFuelConsumed() {
        assertNull(TripService.computeFuelConsumed(null, BigDecimal.ONE, BigDecimal.ONE));
        assertNull(TripService.computeFuelConsumed(BigDecimal.ONE, null, null));
        assertEquals(new BigDecimal("30"), TripService.computeFuelConsumed(new BigDecimal("40"), new BigDecimal("20"), new BigDecimal("30")));
        assertEquals(new BigDecimal("10"), TripService.computeFuelConsumed(new BigDecimal("40"), null, new BigDecimal("30")));
        assertThrows(DomainException.class, () -> TripService.computeFuelConsumed(new BigDecimal("40"), BigDecimal.ZERO, new BigDecimal("41")));
    }

    // ── Creation ───────────────────────────────────────────────────────

    private CreateTripCommand createCommand(LocalDateTime ret, List<TripStopRules.StopInput> stops) {
        return new CreateTripCommand(vehicleId, driverId, null, manager, LocalDate.now().plusDays(1), LocalTime.of(8, 0),
                "Depot", null, null, new BigDecimal("1000"), new BigDecimal("40"), "Delivery", " Client ", null, null,
                ret, List.of(), stops);
    }

    @Test
    @DisplayName("Creating a trip generates a code, links the covering shift, persists the plan and notifies the driver")
    void create_success() {
        db.on("generate_trip_code", row("code", "TRJ-2026-0001"));
        UUID shift = UUID.randomUUID();
        db.on("SELECT id FROM fleet.assignments", row("id", shift));
        LocalDateTime ret = LocalDate.now().plusDays(1).atTime(18, 0);
        StepVerifier.create(service.createTrip(createCommand(ret, null)))
                .assertNext(t -> {
                    assertEquals("TRJ-2026-0001", t.getTripCode());
                    assertEquals(Trip.Status.SCHEDULED, t.getStatus());
                    assertEquals("Client", t.getDestinationLocation());
                    assertEquals(shift, t.getAssignmentId());
                    assertEquals(fleet, t.getFleetId());
                })
                .verifyComplete();
        verify(stopService).persistPlan(any(), argThat(p -> p.size() == 1 && "Client".equals(p.get(0).location().trim())), any());
        verify(notifier).assigned(any(), eq(manager));
        verify(availability).assertTripSlotFree(eq(vehicleId), eq(driverId), any(), any(), isNull());
    }

    @Test
    @DisplayName("A trip code collision surfaces a clear business error")
    void create_codeCollision() {
        db.on("generate_trip_code", row("code", "TRJ-1"));
        doReturn(Mono.error(new DuplicateKeyException("dup"))).when(tripRepository).save(any());
        StepVerifier.create(service.createTrip(createCommand(LocalDate.now().plusDays(1).atTime(18, 0), null)))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_011")).verify();
    }

    @Test
    @DisplayName("A trip without destination nor stops is refused; an unknown driver too")
    void create_invalid() {
        CreateTripCommand noStop = new CreateTripCommand(vehicleId, driverId, null, manager, LocalDate.now().plusDays(1),
                LocalTime.of(8, 0), "Depot", null, null, null, null, null, " ", null, null,
                LocalDate.now().plusDays(1).atTime(18, 0), List.of(), List.of());
        StepVerifier.create(service.createTrip(noStop)).expectError(DomainException.class).verify();
        when(driverPersistence.findById(driverId)).thenReturn(Mono.empty());
        StepVerifier.create(service.createTrip(createCommand(LocalDate.now().plusDays(1).atTime(18, 0), null)))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_001")).verify();
    }

    // ── Departure ──────────────────────────────────────────────────────

    @Test
    @DisplayName("Only a scheduled trip can start")
    void start_wrongState() {
        TripEntity t = trip("DEPARTED");
        StepVerifier.create(service.startTrip(t.getId(), null, manager)).expectErrorSatisfies(e -> assertCode(e, "TRP_010")).verify();
        StepVerifier.create(service.startTrip(UUID.randomUUID(), null, manager)).expectErrorSatisfies(e -> assertCode(e, "TRP_001")).verify();
    }

    @Test
    @DisplayName("Departure refuses a vehicle in maintenance, fuel above the tank and a km index below the odometer")
    void start_guards() {
        TripEntity t = trip("SCHEDULED");
        vehicles.put(vehicleId, vehicle(vehicleId, "MAINTENANCE"));
        StepVerifier.create(service.startTrip(t.getId(), null, manager)).expectErrorSatisfies(e -> assertCode(e, "TRP_004")).verify();
        vehicles.put(vehicleId, vehicle(vehicleId, "AVAILABLE"));
        StepVerifier.create(service.startTrip(t.getId(), new StartTripCommand(null, new BigDecimal("90")), manager))
                .expectError(DomainException.class).verify();
        OperationalParameterEntity op = new OperationalParameterEntity();
        op.setOdometerReading(new BigDecimal("1500"));
        when(operationalRepo.findByVehicleId(vehicleId)).thenReturn(Mono.just(op));
        StepVerifier.create(service.startTrip(t.getId(), new StartTripCommand(new BigDecimal("1400"), null), manager))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_021")).verify();
    }

    @Test
    @DisplayName("Departure is refused while the pre-departure checklist blocks it, before any side effect")
    void start_blockedByChecklist() {
        TripEntity t = trip("SCHEDULED");
        when(checklistGate.assertDepartureAllowed(any()))
                .thenReturn(Mono.error(com.yowyob.fleet.domain.exception.TripChecklistException.majorDefectPending()));
        StepVerifier.create(service.startTrip(t.getId(), null, manager)).expectErrorSatisfies(e -> assertCode(e, "CHK_507")).verify();
        assertEquals("SCHEDULED", t.getStatus());
        assertEquals("AVAILABLE", vehicles.get(vehicleId).getStatus());
        verify(checklistGate).assertDepartureAllowed(t);
    }

    @Test
    @DisplayName("Departure is refused when the pre-departure checklist blocks it, before any change")
    void start_checklistBlocks() {
        TripEntity t = trip("SCHEDULED");
        when(checklistGate.assertDepartureAllowed(any()))
                .thenReturn(Mono.error(com.yowyob.fleet.domain.exception.TripChecklistException.missing()));
        StepVerifier.create(service.startTrip(t.getId(), null, manager)).expectErrorSatisfies(e -> assertCode(e, "CHK_506")).verify();
        assertEquals("SCHEDULED", t.getStatus());
        assertEquals("AVAILABLE", vehicles.get(vehicleId).getStatus());
    }

    @Test
    @DisplayName("Departure is refused while the vehicle or the driver is already on another trip")
    void start_busy() {
        TripEntity t = trip("SCHEDULED");
        when(tripRepository.existsInProgressTripForDriver(eq(driverId), any())).thenReturn(Mono.just(true));
        StepVerifier.create(service.startTrip(t.getId(), null, manager)).expectErrorSatisfies(e -> assertCode(e, "TRP_002")).verify();
        when(tripRepository.existsInProgressTripForVehicle(eq(vehicleId), any())).thenReturn(Mono.just(true));
        StepVerifier.create(service.startTrip(t.getId(), null, manager)).expectErrorSatisfies(e -> assertCode(e, "TRP_003")).verify();
    }

    @Test
    @DisplayName("Departure puts the vehicle on trip, takes the odometer when the plan is outdated and opens the shift")
    void start_success() {
        TripEntity t = trip("SCHEDULED");
        UUID shift = UUID.randomUUID();
        t.setAssignmentId(shift);
        OperationalParameterEntity op = new OperationalParameterEntity();
        op.setOdometerReading(new BigDecimal("1200"));
        when(operationalRepo.findByVehicleId(vehicleId)).thenReturn(Mono.just(op));
        StepVerifier.create(service.startTrip(t.getId(), null, manager))
                .assertNext(trip -> {
                    assertEquals(Trip.Status.DEPARTED, trip.getStatus());
                    assertEquals(new BigDecimal("1200"), trip.getDepartureKmIndex());
                    assertNotNull(trip.getDepartureRegisteredAt());
                })
                .verifyComplete();
        assertEquals("ON_TRIP", vehicles.get(vehicleId).getStatus());
        assertEquals(driverId, vehicles.get(vehicleId).getCurrentDriverId(), "free pair is linked for the trip");
        assertTrue(t.isDriverVehicleLinked());
        assertEquals(shift, db.last("UPDATE fleet.assignments SET status = 'IN_PROGRESS'").bindings().get("id"));
        verify(notifier).departed(any(), eq(manager));
        // Événements des applications clientes : mission partie, véhicule en mission.
        verify(events).record(List.of(new MissionChange(t.getId(), "SCHEDULED", "DEPARTED", null, null),
                new VehicleChange(vehicleId, "AVAILABLE", "ON_TRIP", "mission:" + t.getId())));
    }

    // ── Arrival ────────────────────────────────────────────────────────

    @Test
    @DisplayName("Arrival requires a departed trip and delivered quantities within the loaded ones")
    void arrival_guards() {
        TripEntity scheduled = trip("SCHEDULED");
        ArrivalCommand cmd = new ArrivalCommand(null, null, null, null, null, null);
        StepVerifier.create(service.registerArrival(scheduled.getId(), cmd, driverId)).expectErrorSatisfies(e -> assertCode(e, "TRP_023")).verify();
        TripEntity t = trip("DEPARTED");
        TripDetailEntity line = detail(t.getId(), 10);
        StepVerifier.create(service.registerArrival(t.getId(), new ArrivalCommand(null, null, null, null, null,
                        List.of(new DeliveredDetailInput(line.getId(), 11))), driverId))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_025")).verify();
        t.setStatus("DEPARTED");
        StepVerifier.create(service.registerArrival(t.getId(), new ArrivalCommand(null, null, null, null, null,
                        List.of(new DeliveredDetailInput(UUID.randomUUID(), 1))), driverId))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_024")).verify();
    }

    @Test
    @DisplayName("Arrival records deliveries, keeps an offline time not before departure and closes remaining stops")
    void arrival_success() {
        TripEntity t = trip("DEPARTED");
        TripDetailEntity line = detail(t.getId(), 10);
        LocalDateTime beforeDeparture = LocalDateTime.of(2026, 10, 30, 10, 0);
        StepVerifier.create(service.registerArrival(t.getId(), new ArrivalCommand(beforeDeparture, " ", null, null, "ok",
                        List.of(new DeliveredDetailInput(line.getId(), 8))), driverId))
                .assertNext(trip -> {
                    assertEquals(Trip.Status.ARRIVED, trip.getStatus());
                    assertEquals(LocalDateTime.of(2026, 11, 1, 8, 0), trip.getArrivedAt());
                    assertEquals("Client", trip.getArrivalLocation());
                })
                .verifyComplete();
        assertEquals(8, line.getDeliveredQuantity());
        verify(stopService).completeRemaining(eq(t.getId()), any(), eq("ok"));
        verify(notifier).tourDone(any(), eq(0L), eq(0), eq(driverId));
        verify(events).missionStatusChanged(t.getId(), "DEPARTED", "ARRIVED", null);
    }

    private TripDetailEntity detail(UUID tripId, int qty) {
        TripDetailEntity d = new TripDetailEntity();
        d.setId(UUID.randomUUID());
        d.setTripId(tripId);
        d.setItemType("CARGO");
        d.setQuantity(qty);
        details.put(d.getId(), d);
        return d;
    }

    // ── Return ─────────────────────────────────────────────────────────

    private RegisterReturnCommand returnCmd(String code, LocalDate date, LocalTime time, String km, String fuel,
                                            List<ReturnDetailInput> lines) {
        return new RegisterReturnCommand(code, date, time, "Depot", null, null,
                km == null ? null : new BigDecimal(km), fuel == null ? null : new BigDecimal(fuel), lines);
    }

    @Test
    @DisplayName("Return refuses closed, not departed, early or odometer-reversing records")
    void return_guards() {
        StepVerifier.create(service.registerReturn(returnCmd("NOPE", LocalDate.of(2026, 11, 1), LocalTime.NOON, null, null, null), manager))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_007")).verify();
        TripEntity done = trip("COMPLETED");
        StepVerifier.create(service.registerReturn(returnCmd(done.getTripCode(), LocalDate.of(2026, 11, 1), LocalTime.NOON, null, null, null), manager))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_006")).verify();
        TripEntity scheduled = trip("SCHEDULED");
        StepVerifier.create(service.registerReturn(returnCmd(scheduled.getTripCode(), LocalDate.of(2026, 11, 1), LocalTime.NOON, null, null, null), manager))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_017")).verify();
        TripEntity t = trip("DEPARTED");
        StepVerifier.create(service.registerReturn(returnCmd(t.getTripCode(), LocalDate.of(2026, 11, 1), LocalTime.of(7, 0), null, null, null), manager))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_016")).verify();
        StepVerifier.create(service.registerReturn(returnCmd(t.getTripCode(), LocalDate.of(2026, 11, 1), LocalTime.NOON, "900", null, null), manager))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_012")).verify();
        when(fuelRepo.sumQuantityByVehicleAndPeriod(any(), any(), any())).thenReturn(Mono.just(BigDecimal.ZERO));
        StepVerifier.create(service.registerReturn(returnCmd(t.getTripCode(), LocalDate.of(2026, 11, 1), LocalTime.NOON, "1100", "50", null), manager))
                .expectError(DomainException.class).verify();
    }

    @Test
    @DisplayName("Return computes distance, fuel with refuels and duration, frees the vehicle and updates the odometer")
    void return_success() {
        TripEntity t = trip("ARRIVED");
        t.setDriverVehicleLinked(true);
        VehicleLocalEntity v = vehicle(vehicleId, "ON_TRIP");
        v.setCurrentDriverId(driverId);
        vehicles.put(vehicleId, v);
        when(driverPersistence.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, fleet, "L", "ACTIVE", vehicleId, null, null)));
        when(fuelRepo.sumQuantityByVehicleAndPeriod(eq(vehicleId), any(), any())).thenReturn(Mono.just(new BigDecimal("20")));
        OperationalParameterEntity op = new OperationalParameterEntity();
        op.setOdometerReading(new BigDecimal("1050"));
        when(operationalRepo.findByVehicleId(vehicleId)).thenReturn(Mono.just(op));
        TripDetailEntity line = detail(t.getId(), 5);

        StepVerifier.create(service.registerReturn(returnCmd(t.getTripCode(), LocalDate.of(2026, 11, 1), LocalTime.of(12, 30),
                        "1180", "25", List.of(new ReturnDetailInput(line.getId(), 2))), manager))
                .assertNext(trip -> {
                    assertEquals(Trip.Status.COMPLETED, trip.getStatus());
                    assertEquals(new BigDecimal("180"), trip.getComputedDistanceKm());
                    assertEquals(new BigDecimal("35"), trip.getComputedFuelConsumed());
                    assertEquals(270, trip.getDurationMinutes());
                })
                .verifyComplete();
        assertEquals("AVAILABLE", v.getStatus());
        assertNull(v.getCurrentDriverId(), "the pair linked by the trip is released");
        verify(driverPersistence).updateVehicleAssignment(driverId, null);
        assertEquals(new BigDecimal("1180"), op.getOdometerReading());
        assertEquals(2, line.getReturnQuantity());
        verify(stopService).closeRemaining(t.getId());
        verify(notifier).completed(any(), eq(manager));
        verify(events).missionStatusChanged(t.getId(), "ARRIVED", "COMPLETED", null);
        verify(events).vehicleStatusChanged(vehicleId, "ON_TRIP", "AVAILABLE", "mission:" + t.getId());
    }

    // ── Changes ────────────────────────────────────────────────────────

    @Test
    @DisplayName("A closed trip cannot be modified")
    void change_notModifiable() {
        TripEntity t = trip("COMPLETED");
        StepVerifier.create(service.updateTripDriver(t.getId(), UUID.randomUUID(), manager)).expectErrorSatisfies(e -> assertCode(e, "TRP_008")).verify();
        StepVerifier.create(service.updateTripVehicle(t.getId(), UUID.randomUUID(), manager)).expectErrorSatisfies(e -> assertCode(e, "TRP_008")).verify();
        StepVerifier.create(service.updateTrip(t.getId(), new UpdateTripCommand(manager, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null))).expectErrorSatisfies(e -> assertCode(e, "TRP_008")).verify();
    }

    @Test
    @DisplayName("Changing the driver notifies both the former and the new driver")
    void changeDriver() {
        TripEntity t = trip("SCHEDULED");
        UUID other = UUID.randomUUID();
        when(driverPersistence.findById(other)).thenReturn(Mono.just(new Driver(other, fleet, "L2", "ACTIVE", null, null, null)));
        StepVerifier.create(service.updateTripDriver(t.getId(), other, manager))
                .assertNext(trip -> assertEquals(other, trip.getDriverId())).verifyComplete();
        verify(notifier).unassigned(any(), eq(driverId), eq(manager));
        verify(notifier).assigned(any(), eq(manager));
        UUID ghost = UUID.randomUUID();
        StepVerifier.create(service.updateTripDriver(t.getId(), ghost, manager)).expectErrorSatisfies(e -> assertCode(e, "TRP_001")).verify();
    }

    @Test
    @DisplayName("A replacement vehicle must be of the same fleet and dispatchable")
    void changeVehicle_guards() {
        TripEntity t = trip("SCHEDULED");
        UUID other = UUID.randomUUID();
        VehicleLocalEntity foreign = vehicle(other, "AVAILABLE");
        foreign.setFleetId(UUID.randomUUID());
        vehicles.put(other, foreign);
        StepVerifier.create(service.updateTripVehicle(t.getId(), other, manager)).expectErrorSatisfies(e -> assertCode(e, "TRP_019")).verify();
        vehicles.put(other, vehicle(other, "IMMOBILIZED"));
        StepVerifier.create(service.updateTripVehicle(t.getId(), other, manager)).expectErrorSatisfies(e -> assertCode(e, "TRP_004")).verify();
    }

    @Test
    @DisplayName("Replacing the vehicle of an interrupted trip in progress resumes it and swaps vehicle statuses")
    void changeVehicle_inProgress() {
        TripEntity t = trip("DEPARTED");
        t.setInterruptedAt(LocalDateTime.now().minusHours(1));
        vehicles.put(vehicleId, vehicle(vehicleId, "ON_TRIP"));
        UUID other = UUID.randomUUID();
        vehicles.put(other, vehicle(other, "AVAILABLE"));
        when(notifier.vehicleChange(other)).thenReturn(Mono.just("vehicle LT 2"));
        StepVerifier.create(service.updateTripVehicle(t.getId(), other, manager))
                .assertNext(trip -> assertEquals(other, trip.getVehicleId())).verifyComplete();
        assertNotNull(t.getResumedAt());
        assertEquals("AVAILABLE", vehicles.get(vehicleId).getStatus());
        assertEquals("ON_TRIP", vehicles.get(other).getStatus());
        verify(notifier).updated(any(), eq(manager), argThat(l -> l.get(0).equals("vehicle LT 2")));
        verify(events).missionResumed(t.getId(), "DEPARTED", null);
        verify(events).vehicleStatusChanged(vehicleId, "ON_TRIP", "AVAILABLE", "mission:" + t.getId());
        verify(events).vehicleStatusChanged(other, "AVAILABLE", "ON_TRIP", "mission:" + t.getId());
    }

    @Test
    @DisplayName("Updating a trip applies departure fields, moves the single stop and summarises the changes")
    void updateTrip() {
        TripEntity t = trip("SCHEDULED");
        t.setStartDate(LocalDate.now().plusDays(1));
        t.setScheduledReturnDatetime(LocalDate.now().plusDays(1).atTime(18, 0));
        UpdateTripCommand cmd = new UpdateTripCommand(manager, null, null, null, LocalTime.of(9, 0), "New depot",
                BigDecimal.ONE, BigDecimal.TEN, new BigDecimal("1001"), new BigDecimal("41"), "New mission", "Other client",
                null, null, null);
        StepVerifier.create(service.updateTrip(t.getId(), cmd)).expectNextCount(1).verifyComplete();
        assertEquals(LocalTime.of(9, 0), t.getStartTime());
        assertEquals("New depot", t.getDepartureLocation());
        assertEquals("New mission", t.getMissionObject());
        verify(stopService).moveSingleStop(t.getId(), "Other client", null, null);
        verify(notifier).updated(any(), eq(manager), argThat(l -> l.size() == 3));
        UpdateTripCommand badSlot = new UpdateTripCommand(manager, null, null, null, null, null, null, null, null, null,
                null, null, null, null, LocalDate.now().minusDays(3).atTime(8, 0));
        StepVerifier.create(service.updateTrip(t.getId(), badSlot)).expectErrorSatisfies(e -> assertCode(e, "TRP_015")).verify();
    }

    // ── Cancellation and deletion ──────────────────────────────────────

    @Test
    @DisplayName("Cancelling a trip in progress frees the vehicle and unlinks the pair; closed trips cannot be cancelled")
    void cancel() {
        TripEntity t = trip("DEPARTED");
        t.setDriverVehicleLinked(true);
        VehicleLocalEntity v = vehicle(vehicleId, "ON_TRIP");
        v.setCurrentDriverId(driverId);
        vehicles.put(vehicleId, v);
        StepVerifier.create(service.cancelTrip(t.getId(), "client absent", manager))
                .assertNext(trip -> {
                    assertEquals(Trip.Status.CANCELLED, trip.getStatus());
                    assertEquals("client absent", trip.getCancelReason());
                })
                .verifyComplete();
        assertEquals("AVAILABLE", v.getStatus());
        assertNull(v.getCurrentDriverId());
        verify(notifier).cancelled(any(), eq(manager), eq("client absent"));
        verify(events).missionStatusChanged(t.getId(), "DEPARTED", "CANCELLED", "client absent");
        StepVerifier.create(service.cancelTrip(t.getId(), "again", manager)).expectErrorSatisfies(e -> assertCode(e, "TRP_006")).verify();
        verify(events, times(1)).missionStatusChanged(eq(t.getId()), any(), eq("CANCELLED"), any());
    }

    @Test
    @DisplayName("Only scheduled or cancelled trips can be deleted")
    void delete() {
        TripEntity t = trip("DEPARTED");
        StepVerifier.create(service.deleteTrip(t.getId(), manager)).expectError(IllegalStateException.class).verify();
        TripEntity s = trip("SCHEDULED");
        StepVerifier.create(service.deleteTrip(s.getId(), manager)).verifyComplete();
        assertFalse(trips.containsKey(s.getId()));
        verify(notifier).deleted(any(), eq(manager));
    }

    // ── Reading ────────────────────────────────────────────────────────

    @Test
    @DisplayName("Trip reads are scoped: by code, by id, manager lists, open trips and the driver's own trips")
    void reads() {
        TripEntity t = trip("DEPARTED");
        TripEntity s = trip("SCHEDULED");
        TripDetailEntity d = detail(t.getId(), 3);
        when(detailRepository.findAllByTripIdOrderBySortOrder(t.getId())).thenReturn(Flux.just(d));
        when(detailRepository.findAllByTripIdInOrderBySortOrder(any())).thenReturn(Flux.just(d));
        when(tripRepository.findAllByFleetManagerId(manager)).thenReturn(Flux.just(t, s));
        when(tripRepository.findAllByFleetId(fleet)).thenReturn(Flux.just(t));
        when(tripRepository.findInProgressTripForDriver(driverId)).thenReturn(Mono.just(t));
        when(tripRepository.findAllByDriverId(driverId)).thenReturn(Flux.just(t, s));
        when(accessScope.resolveLocalUserId(driverId)).thenReturn(Mono.empty());

        StepVerifier.create(service.getTripByCode(t.getTripCode(), manager))
                .assertNext(trip -> assertEquals(1, trip.getDetails().size())).verifyComplete();
        StepVerifier.create(service.getTripById(t.getId())).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.getTripById(t.getId(), manager)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.getTripById(UUID.randomUUID())).expectError(DomainException.class).verify();
        // Lists load lines in one grouped query and keep them on the right trip.
        StepVerifier.create(service.getManagerTrips(manager, null))
                .assertNext(trip -> assertEquals(1, trip.getDetails().size()))
                .assertNext(trip -> assertEquals(0, trip.getDetails().size()))
                .verifyComplete();
        StepVerifier.create(service.getManagerTrips(manager, fleet)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.getManagerTrips(manager, null, "scheduled", vehicleId)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.getOpenTrips(manager)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.getMyActiveTrip(driverId)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.getMyTripHistory(driverId)).expectNextCount(2).verifyComplete();
    }

    // ── Mission complements ────────────────────────────────────────────

    @Test
    @DisplayName("Only the driver of a trip in progress can submit a complement; removal needs a line of the trip")
    void submit_guards() {
        TripEntity t = trip("DEPARTED");
        MissionSubmissionInput add = new MissionSubmissionInput("ADD", null, "CARGO", "boxes", 2, null, null, null);
        StepVerifier.create(service.submitMissionComplement(t.getId(), UUID.randomUUID(), add)).expectErrorSatisfies(e -> assertCode(e, "TRP_005")).verify();
        TripEntity s = trip("SCHEDULED");
        StepVerifier.create(service.submitMissionComplement(s.getId(), driverId, add)).expectErrorSatisfies(e -> assertCode(e, "TRP_017")).verify();
        MissionSubmissionInput remove = new MissionSubmissionInput("remove", null, null, null, 1, null, null, null);
        StepVerifier.create(service.submitMissionComplement(t.getId(), driverId, remove)).expectErrorSatisfies(e -> assertCode(e, "TRP_024")).verify();
        UUID stop = UUID.randomUUID();
        MissionSubmissionInput addAtStop = new MissionSubmissionInput("ADD", null, "CARGO", "boxes", 2, null, null, stop);
        StepVerifier.create(service.submitMissionComplement(t.getId(), driverId, addAtStop)).expectError(DomainException.class).verify();
        // An added load needs a description and a positive quantity.
        for (MissionSubmissionInput empty : new MissionSubmissionInput[]{
                new MissionSubmissionInput("ADD", null, "CARGO", null, 2, null, null, null),
                new MissionSubmissionInput("ADD", null, "CARGO", "  ", 2, null, null, null),
                new MissionSubmissionInput("ADD", null, "CARGO", "boxes", 0, null, null, null),
                new MissionSubmissionInput("ADD", null, "CARGO", "boxes", null, null, null, null)}) {
            StepVerifier.create(service.submitMissionComplement(t.getId(), driverId, empty))
                    .expectErrorSatisfies(e -> assertCode(e, "TRP_040")).verify();
        }
    }

    @Test
    @DisplayName("A complement is stored pending and the manager is notified")
    void submit_success() {
        TripEntity t = trip("DEPARTED");
        TripDetailEntity line = detail(t.getId(), 4);
        MissionSubmissionInput remove = new MissionSubmissionInput("REMOVE", line.getId(), null, null, 1, null, "refused", null);
        StepVerifier.create(service.submitMissionComplement(t.getId(), driverId, remove)).expectNextCount(1).verifyComplete();
        verify(submissionRepository).save(argThat(s -> "REMOVE".equals(s.getChangeType()) && "PENDING".equals(s.getStatus())
                && line.getId().equals(s.getDetailId())));
        verify(notifier).submissionCreated(any(), any(), eq(driverId));
    }

    private TripMissionSubmissionEntity submission(UUID tripId, String change, UUID detailId, Integer qty) {
        TripMissionSubmissionEntity s = new TripMissionSubmissionEntity();
        s.setId(UUID.randomUUID());
        s.setTripId(tripId);
        s.setChangeType(change);
        s.setDetailId(detailId);
        s.setQuantity(qty);
        s.setItemType("CARGO");
        s.setNotes("extra");
        s.setStatus("PENDING");
        when(submissionRepository.findByIdAndStatus(s.getId(), "PENDING")).thenReturn(Mono.just(s));
        return s;
    }

    @Test
    @DisplayName("Approving an ADD creates a manifest line; approving a REMOVE reduces it")
    void approveSubmissions() {
        TripEntity t = trip("DEPARTED");
        TripMissionSubmissionEntity add = submission(t.getId(), "ADD", null, null);
        UUID stop = UUID.randomUUID();
        when(stopService.stopForNewLine(t.getId(), null)).thenReturn(Mono.just(stop));
        StepVerifier.create(service.approveMissionSubmission(add.getId(), manager)).expectNextCount(1).verifyComplete();
        assertEquals("APPROVED", add.getStatus());
        verify(detailRepository).save(argThat(d -> d.getQuantity() == 1 && "extra".equals(d.getDescription()) && stop.equals(d.getStopId())));

        TripDetailEntity line = detail(t.getId(), 5);
        TripMissionSubmissionEntity remove = submission(t.getId(), "REMOVE", line.getId(), 7);
        StepVerifier.create(service.approveMissionSubmission(remove.getId(), manager)).expectNextCount(1).verifyComplete();
        assertEquals(0, line.getQuantity());
        verify(notifier, times(2)).submissionReviewed(any(), any(), eq(true), eq(manager));

        StepVerifier.create(service.approveMissionSubmission(UUID.randomUUID(), manager)).expectError(DomainException.class).verify();
    }

    @Test
    @DisplayName("Rejecting a complement stores the reason; submissions are listed for the driver")
    void rejectAndList() {
        TripEntity t = trip("DEPARTED");
        TripMissionSubmissionEntity sub = submission(t.getId(), "ADD", null, 2);
        StepVerifier.create(service.rejectMissionSubmission(sub.getId(), "not allowed", manager)).verifyComplete();
        assertEquals("REJECTED", sub.getStatus());
        assertEquals("not allowed", sub.getRejectionReason());
        verify(notifier).submissionReviewed(any(), eq(sub), eq(false), eq(manager));
        when(submissionRepository.findAllByTripIdOrderByCreatedAtDesc(t.getId())).thenReturn(Flux.just(sub));
        StepVerifier.create(service.listSubmissions(t.getId(), driverId)).expectNext(sub).verifyComplete();
        StepVerifier.create(service.listSubmissions(UUID.randomUUID(), driverId)).expectError(DomainException.class).verify();
    }
}
