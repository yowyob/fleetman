package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.MaintenanceWorkflowException;
import com.yowyob.fleet.domain.exception.OperationException;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.Expense;
import com.yowyob.fleet.domain.model.Incident;
import com.yowyob.fleet.domain.model.Maintenance;
import com.yowyob.fleet.domain.model.Vehicle;
import com.yowyob.fleet.domain.ports.in.ManageExpenseUseCase;
import com.yowyob.fleet.domain.ports.in.ManageIncidentUseCase.CreateIncidentCommand;
import com.yowyob.fleet.domain.ports.in.ManageIncidentUseCase.UpdateIncidentCommand;
import com.yowyob.fleet.domain.ports.in.ManageMaintenanceUseCase.CreateMaintenanceCommand;
import com.yowyob.fleet.domain.ports.in.ManageMaintenanceUseCase.TransitionCommand;
import com.yowyob.fleet.domain.ports.in.ManageMaintenanceUseCase.UpdateMaintenanceCommand;
import com.yowyob.fleet.domain.ports.out.*;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.MaintenanceParameterEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.OperationalParameterEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.MaintenanceParameterR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.OperationalParameterR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MaintenanceAndIncidentServiceTest {

    final UUID manager = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();
    final UUID driverId = UUID.randomUUID();

    VehiclePersistencePort vehicles = Reactive.mock(VehiclePersistencePort.class);
    DriverPersistencePort drivers = Reactive.mock(DriverPersistencePort.class);
    OperationEventPort eventPort = Reactive.mock(OperationEventPort.class);
    SendAlertPort alerts = Reactive.mock(SendAlertPort.class);
    UserLocalR2dbcRepository userRepo = Reactive.mock(UserLocalR2dbcRepository.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    FakeDb db = new FakeDb();

    private static void assertCode(Throwable e, DomainException expected) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(expected.getBusinessCode(), ((DomainException) e).getBusinessCode());
    }

    @BeforeEach
    void common() {
        when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(new Vehicle(vehicleId, fleet, manager, null, null,
                "LT 1", null, null, null, null, null, null, null, null, null, null, "AVAILABLE", null, null, null,
                List.of(), null, null, null, null, null)));
        when(drivers.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, fleet, "L", "ACTIVE", null, null, null)));
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        UserLocalEntity u = new UserLocalEntity();
        u.setId(manager);
        u.setEmail("m@x.cm");
        u.setFirstName("John");
        u.setLastName("Doe");
        when(userRepo.findById(any(UUID.class))).thenReturn(Mono.just(u));
        when(alerts.sendInApp(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
    }

    @Nested
    @DisplayName("Maintenance service")
    class Maintenances {

        MaintenancePersistencePort persistence = Reactive.mock(MaintenancePersistencePort.class);
        MaintenanceParameterR2dbcRepository paramRepo = Reactive.mock(MaintenanceParameterR2dbcRepository.class);
        ManageExpenseUseCase expenses = Reactive.mock(ManageExpenseUseCase.class);
        OperationalParameterR2dbcRepository operationalRepo = Reactive.mock(OperationalParameterR2dbcRepository.class);
        OperationNotifier notifications = Reactive.mock(OperationNotifier.class);
        final com.yowyob.fleet.application.service.integration.IntegrationEventRecorder events = org.mockito.Mockito.mock(com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.class, inv -> reactor.core.publisher.Mono.empty());
        OperationLookup lookup = new OperationLookup(db.client, accessScope, events);
        MaintenanceService service;
        final Map<UUID, Maintenance> store = new HashMap<>();
        final MaintenanceParameterEntity params = new MaintenanceParameterEntity();

        @BeforeEach
        void setUp() {
            service = new MaintenanceService(persistence, vehicles, drivers, eventPort, alerts, paramRepo, userRepo, expenses,
                    operationalRepo, lookup, notifications);
            when(persistence.save(any())).thenAnswer(inv -> {
                Maintenance m = inv.getArgument(0);
                if (m.getId() == null) m.setId(UUID.randomUUID());
                store.put(m.getId(), m);
                return Mono.just(m);
            });
            when(persistence.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(store.get(inv.<UUID>getArgument(0))));
            when(paramRepo.findByVehicleId(vehicleId)).thenReturn(Mono.just(params));
            when(paramRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
            OperationalParameterEntity op = new OperationalParameterEntity();
            op.setOdometerReading(new BigDecimal("42000"));
            when(operationalRepo.findByVehicleId(vehicleId)).thenReturn(Mono.just(op));
            db.on("FROM fleet.vehicles v LEFT JOIN fleet.fleets f", row("id", vehicleId, "fleet_id", fleet,
                    "license_plate", "LT 1", "company_id", UUID.randomUUID(), "status", "AVAILABLE"));
            db.on("AS n, username", row("n", "John Doe", "username", "john"));
        }

        private CreateMaintenanceCommand create(Maintenance.Status status, UUID actor, UUID driver, LocalDateTime plannedAt) {
            return new CreateMaintenanceCommand("OIL_CHANGE", new BigDecimal("50000"), null, 11.5, 3.8, "Garage",
                    vehicleId, driver, status, null, false, plannedAt, actor);
        }

        @Test
        @DisplayName("A completed intervention entered afterwards updates the maintenance parameters and the expense")
        void create_completed() {
            StepVerifier.create(service.createMaintenance(create(null, manager, driverId, null)))
                    .assertNext(m -> {
                        assertEquals(Maintenance.Status.COMPLETED, m.getStatus());
                        assertEquals("John Doe", m.getDriverFullName());
                        assertEquals("LT 1", m.getVehicleRegistrationNumber());
                    })
                    .verifyComplete();
            assertEquals(LocalDate.now(), params.getLastMaintenanceAt());
            assertEquals(new BigDecimal("42000"), params.getLastMaintenanceKm());
            assertEquals("UP_TO_DATE", params.getMaintenanceStatus());
            verify(expenses).syncAutoExpense(eq(Expense.ExpenseType.MAINTENANCE), any(), eq(new BigDecimal("50000")),
                    eq("Maintenance : OIL_CHANGE"), eq(vehicleId), eq(driverId));
            verify(notifications).maintenanceCreated(any(), eq(manager));
        }

        @Test
        @DisplayName("A driver only requests a maintenance; the manager is alerted")
        void create_requestByDriver() {
            db.on("FROM fleet.drivers WHERE user_id = :u AND deleted_at IS NULL", row("d", true));
            StepVerifier.create(service.createMaintenance(create(Maintenance.Status.IN_PROGRESS, driverId, null, null)))
                    .assertNext(m -> {
                        assertEquals(Maintenance.Status.REQUESTED, m.getStatus());
                        assertEquals(driverId, m.getRequestedBy());
                    })
                    .verifyComplete();
            verify(alerts, timeout(1000)).sendInApp(argThat(a -> a.getManagerId().equals(manager)));
            verify(alerts, timeout(1000)).sendEmail(any(), eq("m@x.cm"));
            assertNull(params.getLastMaintenanceAt());
        }

        @Test
        @DisplayName("Starting work sends an available vehicle to the workshop; a vehicle on trip must come back first")
        void create_inProgress() {
            StepVerifier.create(service.createMaintenance(create(Maintenance.Status.IN_PROGRESS, manager, null, null)))
                    .assertNext(m -> assertEquals(Maintenance.Status.IN_PROGRESS, m.getStatus()))
                    .verifyComplete();
            assertTrue(db.ran("SET status = 'MAINTENANCE'"));
            db.on("FROM fleet.vehicles v LEFT JOIN fleet.fleets f", row("id", vehicleId, "fleet_id", fleet,
                    "license_plate", "LT 1", "company_id", null, "status", "ON_TRIP"));
            StepVerifier.create(service.createMaintenance(create(Maintenance.Status.IN_PROGRESS, manager, null, null)))
                    .expectErrorSatisfies(e -> assertCode(e, MaintenanceWorkflowException.vehicleOnTrip())).verify();
        }

        @Test
        @DisplayName("Creation fails for an unknown vehicle or driver")
        void create_unknown() {
            when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.empty());
            StepVerifier.create(service.createMaintenance(create(null, manager, null, null)))
                    .expectErrorSatisfies(e -> assertCode(e, OperationException.vehicleNotFound(vehicleId))).verify();
            when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(new Vehicle(vehicleId, fleet, manager, null, null,
                    "LT 1", null, null, null, null, null, null, null, null, null, null, "AVAILABLE", null, null, null,
                    List.of(), null, null, null, null, null)));
            UUID ghost = UUID.randomUUID();
            StepVerifier.create(service.createMaintenance(create(null, manager, ghost, null)))
                    .expectErrorSatisfies(e -> assertCode(e, OperationException.driverNotFound(ghost))).verify();
        }

        @Test
        @DisplayName("Workflow: plan, start, complete releases the workshop and syncs the expense")
        void transition_flow() {
            Maintenance m = service.createMaintenance(create(Maintenance.Status.REQUESTED, manager, null, null)).block();
            UUID id = m.getId();
            StepVerifier.create(service.transition(new TransitionCommand(id, manager, "plan", LocalDateTime.now().plusDays(1),
                    "Garage X", null, null, null))).assertNext(x -> assertEquals(Maintenance.Status.PLANNED, x.getStatus())).verifyComplete();
            StepVerifier.create(service.transition(new TransitionCommand(id, manager, "START", null, null, null, null, null)))
                    .assertNext(x -> assertEquals(Maintenance.Status.IN_PROGRESS, x.getStatus())).verifyComplete();
            db.onUpdate("SET status = 'AVAILABLE'", 1);
            StepVerifier.create(service.transition(new TransitionCommand(id, manager, "complete", null, null,
                    new BigDecimal("65000"), "done", null))).assertNext(x -> assertEquals(Maintenance.Status.COMPLETED, x.getStatus())).verifyComplete();
            assertTrue(db.ran("SET status = 'AVAILABLE'"));
            verify(notifications, times(3)).maintenanceTransition(any(), eq(manager));
            // Fin d'atelier effective (1 ligne modifiée) : le véhicule redevient disponible pour les applications clientes.
            verify(events).vehicleStatusChanged(m.getVehicleId(), "MAINTENANCE", "AVAILABLE", "maintenance:" + id);
            StepVerifier.create(service.transition(new TransitionCommand(id, manager, "FLY", null, null, null, null, null)))
                    .expectError(MaintenanceWorkflowException.class).verify();
            StepVerifier.create(service.transition(new TransitionCommand(UUID.randomUUID(), manager, "START", null, null, null, null, null)))
                    .expectError(OperationException.class).verify();
        }

        @Test
        @DisplayName("Cancelling a maintenance in progress releases the vehicle and removes its expense")
        void transition_cancel() {
            Maintenance m = service.createMaintenance(create(Maintenance.Status.IN_PROGRESS, manager, null, null)).block();
            StepVerifier.create(service.transition(new TransitionCommand(m.getId(), manager, "CANCEL", null, null, null, null, "no parts")))
                    .assertNext(x -> assertEquals(Maintenance.Status.CANCELLED, x.getStatus())).verifyComplete();
            verify(expenses).deleteAutoExpenses(m.getId());
            assertTrue(db.ran("SET status = 'AVAILABLE'"));
        }

        @Test
        @DisplayName("Update changes report, cost and place; delete removes expenses then the record")
        void updateAndDelete() {
            Maintenance m = service.createMaintenance(create(null, manager, null, null)).block();
            StepVerifier.create(service.update(new UpdateMaintenanceCommand(m.getId(), null, new BigDecimal("70000"), "rep", 1.0, 2.0, "G2")))
                    .assertNext(x -> {
                        assertEquals("rep", x.getReport());
                        assertEquals("G2", x.getLocationName());
                        assertEquals(new BigDecimal("70000"), x.getCost());
                    })
                    .verifyComplete();
            StepVerifier.create(service.update(new UpdateMaintenanceCommand(UUID.randomUUID(), null, null, null, null, null, null)))
                    .expectError(OperationException.class).verify();
            when(persistence.existsById(m.getId())).thenReturn(Mono.just(true));
            when(persistence.existsById(argThat(x -> !m.getId().equals(x)))).thenReturn(Mono.just(false));
            StepVerifier.create(service.delete(m.getId())).verifyComplete();
            verify(persistence).deleteById(m.getId());
            StepVerifier.create(service.delete(UUID.randomUUID())).expectError(OperationException.class).verify();
        }

        @Test
        @DisplayName("Reads: by id, manager, vehicle, driver, date range and driver view")
        void reads() {
            Maintenance m = service.createMaintenance(create(null, manager, null, null)).block();
            Maintenance old = new Maintenance(UUID.randomUUID(), "old", null, LocalDateTime.now().minusYears(1), null, null,
                    null, vehicleId, null, null, null);
            when(persistence.findAllByManagerId(manager)).thenReturn(Flux.just(m, old));
            when(persistence.findByVehicleId(vehicleId)).thenReturn(Flux.just(m));
            when(persistence.findByDriverId(driverId)).thenReturn(Flux.just(m));
            when(persistence.countByDriverId(driverId)).thenReturn(Mono.just(1L));
            when(persistence.findForDriver(driverId, vehicleId)).thenReturn(Flux.just(m));
            db.on("SELECT assigned_vehicle_id", row("assigned_vehicle_id", vehicleId));
            StepVerifier.create(service.getById(m.getId())).expectNext(m).verifyComplete();
            StepVerifier.create(service.getById(UUID.randomUUID())).expectError(OperationException.class).verify();
            StepVerifier.create(service.getAllByManager(manager)).expectNextCount(2).verifyComplete();
            StepVerifier.create(service.getByVehicleId(vehicleId)).expectNext(m).verifyComplete();
            StepVerifier.create(service.getByVehicleId(UUID.randomUUID())).expectError(OperationException.class).verify();
            StepVerifier.create(service.getByDriverId(driverId)).expectNext(m).verifyComplete();
            StepVerifier.create(service.countByDriverId(driverId)).expectNext(1L).verifyComplete();
            StepVerifier.create(service.getByDateRange(LocalDateTime.now().minusDays(1), LocalDateTime.now().plusDays(1), manager))
                    .expectNext(m).verifyComplete();
            StepVerifier.create(service.getForDriver(driverId)).expectNext(m).verifyComplete();
        }
    }

    @Nested
    @DisplayName("Incident service")
    class Incidents {

        IncidentPersistencePort persistence = Reactive.mock(IncidentPersistencePort.class);
        IncidentCaseService caseService = Reactive.mock(IncidentCaseService.class);
        IncidentImpactService impact = Reactive.mock(IncidentImpactService.class);
        IncidentNotifier notifier = Reactive.mock(IncidentNotifier.class);
        TripR2dbcRepository tripRepository = Reactive.mock(TripR2dbcRepository.class);
        IncidentService service;
        final Map<UUID, Incident> store = new HashMap<>();

        @BeforeEach
        void setUp() {
            service = new IncidentService(persistence, vehicles, drivers, eventPort, alerts, userRepo, caseService, impact,
                    notifier, accessScope, tripRepository);
            when(persistence.save(any())).thenAnswer(inv -> {
                Incident i = inv.getArgument(0);
                if (i.getId() == null) i.setId(UUID.randomUUID());
                store.put(i.getId(), i);
                return Mono.just(i);
            });
            when(persistence.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(store.get(inv.<UUID>getArgument(0))));
            when(impact.applyImpact(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
            when(impact.applyImpact(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
            when(impact.describeImpact(any())).thenReturn(Mono.just(" Vehicle immobilised."));
            when(eventPort.publishIncidentReported(any())).thenReturn(Mono.error(new RuntimeException("kafka down")));
        }

        private CreateIncidentCommand create(UUID driver, LocalDateTime at, Incident.Severity severity) {
            return new CreateIncidentCommand(Incident.Type.ACCIDENT, "Crash", severity, at, false, 11.5, 3.8, "Paul", "699",
                    "driver", vehicleId, driver, manager, null);
        }

        @Test
        @DisplayName("Declaring an incident in the future is refused")
        void create_future() {
            StepVerifier.create(service.createIncident(create(driverId, LocalDateTime.now().plusDays(1), null)))
                    .expectErrorSatisfies(e -> assertCode(e, OperationException.incidentDateInFuture())).verify();
        }

        @Test
        @DisplayName("Without driver, the driver of the trip in progress is concerned; the case is opened and notified")
        void create_tripDriver() {
            TripEntity trip = new TripEntity();
            trip.setDriverId(driverId);
            when(tripRepository.findInProgressTripsForVehicle(vehicleId)).thenReturn(Flux.just(trip));
            StepVerifier.create(service.createIncident(create(null, null, Incident.Severity.CRITICAL)))
                    .assertNext(i -> {
                        assertEquals(driverId, i.getDriverId());
                        assertEquals("John Doe", i.getDriverFullName());
                        assertEquals("LT 1", i.getVehicleRegistration());
                        assertTrue(i.immobilizesVehicle(), "not drivable");
                        assertEquals("Paul", i.getWitnessName());
                    })
                    .verifyComplete();
            verify(caseService).open(any(), eq(manager), isNull());
            verify(notifier).declared(any(), eq(manager), eq(" Vehicle immobilised."));
            verify(alerts, timeout(1000)).sendEmail(argThat(a -> a.getTitle().equals("Incident grave signalé")), eq("m@x.cm"));
        }

        @Test
        @DisplayName("A named driver must exist and belong to the vehicle's fleet")
        void create_driverChecks() {
            UUID other = UUID.randomUUID();
            StepVerifier.create(service.createIncident(create(other, null, null)))
                    .expectErrorSatisfies(e -> assertCode(e, OperationException.driverNotFound(other))).verify();
            when(drivers.findById(other)).thenReturn(Mono.just(new Driver(other, UUID.randomUUID(), "L", "ACTIVE", null, null, null)));
            StepVerifier.create(service.createIncident(create(other, null, null)))
                    .expectErrorSatisfies(e -> assertEquals("DRV_026", ((DomainException) e).getBusinessCode())).verify();
            when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.empty());
            StepVerifier.create(service.createIncident(create(driverId, null, null)))
                    .expectErrorSatisfies(e -> assertCode(e, OperationException.vehicleNotFound(vehicleId))).verify();
        }

        @Test
        @DisplayName("Updating an open incident changes its fields and re-applies the impact; a closed one is frozen")
        void update() {
            Incident i = service.createIncident(create(driverId, null, Incident.Severity.LOW)).block();
            StepVerifier.create(service.update(new UpdateIncidentCommand(i.getId(), "d2", Incident.Severity.HIGH, "rep", "W",
                    "C", "PV", "INS", 1.0, 2.0))).assertNext(x -> {
                        assertEquals(Incident.Severity.HIGH, x.getSeverity());
                        assertEquals("PV", x.getPoliceReportNumber());
                        assertEquals("W", x.getWitnessName());
                    }).verifyComplete();
            verify(impact).applyImpact(any());
            i.close();
            StepVerifier.create(service.update(new UpdateIncidentCommand(i.getId(), null, null, null, null, null, null, null, null, null)))
                    .expectErrorSatisfies(e -> assertCode(e, OperationException.incidentAlreadyClosed(i.getId()))).verify();
            StepVerifier.create(service.update(new UpdateIncidentCommand(UUID.randomUUID(), null, null, null, null, null, null, null, null, null)))
                    .expectError(OperationException.class).verify();
        }

        @Test
        @DisplayName("Reads and KPIs delegate to persistence with zero defaults")
        void reads() {
            Incident i = service.createIncident(create(driverId, null, null)).block();
            when(persistence.findAllByManagerId(manager)).thenReturn(Flux.just(i));
            when(persistence.findByVehicleId(vehicleId)).thenReturn(Flux.just(i));
            when(persistence.findByDriverId(driverId)).thenReturn(Flux.just(i));
            when(persistence.findByType(any(), any())).thenReturn(Flux.just(i));
            when(persistence.findBySeverity(any(), any())).thenReturn(Flux.just(i));
            when(persistence.findByStatus(any(), any())).thenReturn(Flux.just(i));
            when(persistence.findOpenIncidents(manager)).thenReturn(Flux.just(i));
            when(persistence.findByDateRange(any(), any(), any())).thenReturn(Flux.just(i));
            when(persistence.countByVehicleId(vehicleId)).thenReturn(Mono.just(1L));
            StepVerifier.create(service.getById(i.getId())).expectNext(i).verifyComplete();
            StepVerifier.create(service.getById(UUID.randomUUID())).expectError(OperationException.class).verify();
            StepVerifier.create(service.getAllByManager(manager)).expectNext(i).verifyComplete();
            StepVerifier.create(service.getByVehicleId(vehicleId)).expectNext(i).verifyComplete();
            StepVerifier.create(service.getByDriverId(driverId)).expectNext(i).verifyComplete();
            StepVerifier.create(service.getByType(Incident.Type.ACCIDENT, manager)).expectNext(i).verifyComplete();
            StepVerifier.create(service.getBySeverity(Incident.Severity.LOW, manager)).expectNext(i).verifyComplete();
            StepVerifier.create(service.getByStatus(Incident.Status.REPORTED, manager)).expectNext(i).verifyComplete();
            StepVerifier.create(service.getOpenIncidents(manager)).expectNext(i).verifyComplete();
            StepVerifier.create(service.getByDateRange(null, null, manager)).expectNext(i).verifyComplete();
            StepVerifier.create(service.countByVehicleId(vehicleId)).expectNext(1L).verifyComplete();
            StepVerifier.create(service.getTotalCostByVehicleId(vehicleId)).expectNext(BigDecimal.ZERO).verifyComplete();
            StepVerifier.create(service.getTotalCostByDriverId(driverId)).expectNext(BigDecimal.ZERO).verifyComplete();
        }
    }
}
