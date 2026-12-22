package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.PreventiveMaintenanceException;
import com.yowyob.fleet.domain.model.*;
import com.yowyob.fleet.domain.ports.in.ManageMaintenancePlanUseCase.CreatePlanCommand;
import com.yowyob.fleet.domain.ports.in.ManageMaintenancePlanUseCase.UpdatePlanCommand;
import com.yowyob.fleet.domain.ports.out.*;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.MaintenanceParameterEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.MaintenanceParameterR2dbcRepository;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Preventive maintenance plans and the alerts they raise per vehicle. */
class PreventiveMaintenanceServiceTest {

    MaintenancePlanPersistencePort planPort = Reactive.mock(MaintenancePlanPersistencePort.class);
    MaintenanceAlertPersistencePort alertPort = Reactive.mock(MaintenanceAlertPersistencePort.class);
    VehiclePersistencePort vehiclePort = Reactive.mock(VehiclePersistencePort.class);
    FleetRepositoryPort fleetPort = Reactive.mock(FleetRepositoryPort.class);
    MaintenancePersistencePort maintenancePort = Reactive.mock(MaintenancePersistencePort.class);
    MaintenanceParameterR2dbcRepository paramRepo = Reactive.mock(MaintenanceParameterR2dbcRepository.class);
    PreventiveMaintenanceService service = new PreventiveMaintenanceService(planPort, alertPort, vehiclePort, fleetPort,
            maintenancePort, paramRepo);

    final UUID manager = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        when(planPort.save(any())).thenAnswer(inv -> {
            MaintenancePlan p = inv.getArgument(0);
            if (p.getId() == null) p.setId(UUID.randomUUID());
            return Mono.just(p);
        });
        when(alertPort.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(fleetPort.findById(fleet)).thenReturn(Mono.just(new Fleet(fleet, manager, "North", null, null, null, 0, null)));
        vehicle(12000f, LocalDate.now().minusDays(200));
    }

    private void vehicle(Float mileage, LocalDate lastMaintenance) {
        Vehicle v = new Vehicle(vehicleId, fleet, manager, null, null, "LT 1", null, null, null, null, null, null, null,
                null, null, null, "AVAILABLE", null, null, null, List.of(), null,
                new VehicleParameters.Maintenance(lastMaintenance, null, null, null, null),
                new VehicleParameters.Operational(true, 0f, "50%", mileage, mileage, 0f, null, null), null, null);
        when(vehiclePort.getLocalDataById(vehicleId)).thenReturn(Mono.just(v));
        when(vehiclePort.getVehiclesByManager(manager)).thenReturn(Flux.just(v));
    }

    private MaintenancePlan plan(MaintenancePlan.PlanScope scope, Integer km, Integer days) {
        MaintenancePlan p = new MaintenancePlan(UUID.randomUUID(), MaintenancePlan.MaintenanceType.OIL_CHANGE, scope, fleet,
                scope == MaintenancePlan.PlanScope.VEHICLE ? vehicleId : null, manager, null, null, km, days, null, null,
                true, null, null);
        when(planPort.findById(p.getId())).thenReturn(Mono.just(p));
        return p;
    }

    @Test
    @DisplayName("Creating a plan checks fleet and vehicle membership")
    void create_validation() {
        UUID ghost = UUID.randomUUID();
        StepVerifier.create(service.createPlan(new CreatePlanCommand(MaintenancePlan.MaintenanceType.OIL_CHANGE,
                        MaintenancePlan.PlanScope.FLEET, ghost, null, manager, null, null, 5000, null, null, null)))
                .expectError(PreventiveMaintenanceException.class).verify();
        UUID otherVehicle = UUID.randomUUID();
        StepVerifier.create(service.createPlan(new CreatePlanCommand(MaintenancePlan.MaintenanceType.OIL_CHANGE,
                        MaintenancePlan.PlanScope.VEHICLE, fleet, otherVehicle, manager, null, null, 5000, null, null, null)))
                .expectError(PreventiveMaintenanceException.class).verify();
        when(vehiclePort.getLocalDataById(otherVehicle)).thenReturn(Mono.just(new Vehicle(otherVehicle, UUID.randomUUID(), manager,
                null, null, "X", null, null, null, null, null, null, null, null, null, null, "AVAILABLE", null, null, null,
                List.of(), null, null, null, null, null)));
        StepVerifier.create(service.createPlan(new CreatePlanCommand(MaintenancePlan.MaintenanceType.OIL_CHANGE,
                        MaintenancePlan.PlanScope.VEHICLE, fleet, otherVehicle, manager, null, null, 5000, null, null, null)))
                .expectError(IllegalArgumentException.class).verify();
    }

    @Test
    @DisplayName("A new plan immediately raises alerts for the vehicles already in the alert zone")
    void create_raisesAlerts() {
        StepVerifier.create(service.createPlan(new CreatePlanCommand(MaintenancePlan.MaintenanceType.OIL_CHANGE,
                        MaintenancePlan.PlanScope.VEHICLE, fleet, vehicleId, manager, "Oil", null, null, 180, null, 30)))
                .assertNext(p -> assertEquals("Oil", p.getLabel())).verifyComplete();
        verify(alertPort, timeout(1000)).save(argThat(a -> a.getStatus() == MaintenanceAlert.AlertStatus.DUE
                && a.getTriggerType() == MaintenanceAlert.TriggerType.DATE));
        StepVerifier.create(service.createPlan(new CreatePlanCommand(MaintenancePlan.MaintenanceType.TIRE_ROTATION,
                MaintenancePlan.PlanScope.FLEET, fleet, null, manager, null, null, 10000, null, null, null))).expectNextCount(1).verifyComplete();
    }

    @Test
    @DisplayName("Mileage close to the target raises an upcoming alert based on the last maintenance km")
    void evaluate_mileage() {
        MaintenanceParameterEntity params = new MaintenanceParameterEntity();
        params.setLastMaintenanceKm(new BigDecimal("7500"));
        when(paramRepo.findByVehicleId(vehicleId)).thenReturn(Mono.just(params));
        MaintenancePlan p = plan(MaintenancePlan.PlanScope.FLEET, 5000, null);
        when(planPort.findActiveByFleetId(fleet)).thenReturn(Flux.just(p));
        StepVerifier.create(service.evaluatePlansForVehicle(vehicleId))
                .assertNext(a -> {
                    assertEquals(MaintenanceAlert.TriggerType.MILEAGE, a.getTriggerType());
                    assertEquals(MaintenanceAlert.AlertStatus.UPCOMING, a.getStatus());
                    assertEquals(12500f, a.getTargetKm());
                    assertEquals(500f, a.getKmRemaining());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Without a recorded maintenance, the first reading becomes a fixed km baseline so the alert can fire")
    void evaluate_anchorsBaselineWhenNoMaintenanceRecorded() {
        MaintenanceParameterEntity params = new MaintenanceParameterEntity();
        when(paramRepo.findByVehicleId(vehicleId)).thenReturn(Mono.just(params));
        when(paramRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        MaintenancePlan p = plan(MaintenancePlan.PlanScope.FLEET, 5000, null);
        when(planPort.findActiveByFleetId(fleet)).thenReturn(Flux.just(p));

        // First evaluation at 12,000 km: baseline stored, target 17,000 km, too far for an alert.
        StepVerifier.create(service.evaluatePlansForVehicle(vehicleId)).verifyComplete();
        assertEquals(0, new BigDecimal("12000").compareTo(params.getLastMaintenanceKm()));

        // Later at 16,800 km the target stays at 17,000 km instead of following the odometer.
        vehicle(16800f, LocalDate.now().minusDays(200));
        StepVerifier.create(service.evaluatePlansForVehicle(vehicleId))
                .assertNext(a -> {
                    assertEquals(MaintenanceAlert.TriggerType.MILEAGE, a.getTriggerType());
                    assertEquals(17000f, a.getTargetKm());
                })
                .verifyComplete();
        verify(paramRepo, times(1)).save(any());
    }

    @Test
    @DisplayName("An existing active alert is refreshed instead of duplicated; vehicles far from thresholds get none")
    void evaluate_existingAndNone() {
        MaintenancePlan p = plan(MaintenancePlan.PlanScope.FLEET, 5000, 365);
        when(planPort.findActiveByFleetId(fleet)).thenReturn(Flux.just(p));
        MaintenanceAlert existing = new MaintenanceAlert(UUID.randomUUID(), p.getId(), MaintenancePlan.MaintenanceType.OIL_CHANGE,
                vehicleId, "LT 1", fleet, manager, null, MaintenanceAlert.TriggerType.MILEAGE, 0f, 15000f, 12000f, 3000f,
                null, null, null, null, null, null, null);
        when(alertPort.findActiveByVehicleAndType(vehicleId, "OIL_CHANGE")).thenReturn(Mono.just(existing));
        MaintenanceParameterEntity params = new MaintenanceParameterEntity();
        params.setLastMaintenanceKm(new BigDecimal("10000"));
        when(paramRepo.findByVehicleId(vehicleId)).thenReturn(Mono.just(params));
        vehicle(14800f, LocalDate.now());
        StepVerifier.create(service.evaluateAllPlans(manager)).expectNext(existing).verifyComplete();
        assertEquals(14800f, existing.getCurrentKm());
        vehicle(100f, LocalDate.now());
        StepVerifier.create(service.evaluateAllPlans(manager)).verifyComplete();
        when(vehiclePort.getLocalDataById(vehicleId)).thenReturn(Mono.empty());
        StepVerifier.create(service.evaluatePlansForVehicle(vehicleId)).expectError(PreventiveMaintenanceException.class).verify();
    }

    @Test
    @DisplayName("Plans can be read, updated, toggled and deleted")
    void plansCrud() {
        MaintenancePlan p = plan(MaintenancePlan.PlanScope.FLEET, 5000, null);
        when(planPort.findByFleetId(fleet)).thenReturn(Flux.just(p));
        when(planPort.findByVehicleId(vehicleId)).thenReturn(Flux.just(p));
        when(planPort.findByManagerId(manager)).thenReturn(Flux.just(p));
        StepVerifier.create(service.getPlanById(p.getId())).expectNext(p).verifyComplete();
        StepVerifier.create(service.getPlanById(UUID.randomUUID())).expectError(PreventiveMaintenanceException.class).verify();
        StepVerifier.create(service.getPlansByFleet(fleet)).expectNext(p).verifyComplete();
        StepVerifier.create(service.getPlansByVehicle(vehicleId)).expectNext(p).verifyComplete();
        StepVerifier.create(service.getPlansByManager(manager)).expectNext(p).verifyComplete();
        StepVerifier.create(service.updatePlan(new UpdatePlanCommand(p.getId(), "Oil", "d", 6000, 180, 600, 15, false)))
                .assertNext(x -> {
                    assertEquals(6000, x.getIntervalKm());
                    assertFalse(x.isActive());
                })
                .verifyComplete();
        StepVerifier.create(service.updatePlan(new UpdatePlanCommand(UUID.randomUUID(), null, null, null, null, null, null, null)))
                .expectError(PreventiveMaintenanceException.class).verify();
        StepVerifier.create(service.togglePlan(p.getId(), true)).assertNext(x -> assertTrue(x.isActive())).verifyComplete();
        StepVerifier.create(service.togglePlan(UUID.randomUUID(), true)).expectError(PreventiveMaintenanceException.class).verify();
        when(planPort.existsById(p.getId())).thenReturn(Mono.just(true));
        when(planPort.existsById(argThat(x -> !p.getId().equals(x)))).thenReturn(Mono.just(false));
        StepVerifier.create(service.deletePlan(p.getId())).verifyComplete();
        StepVerifier.create(service.deletePlan(UUID.randomUUID())).expectError(PreventiveMaintenanceException.class).verify();
    }

    @Test
    @DisplayName("An alert is resolved only once, by a real maintenance of the same vehicle")
    void resolveAlert() {
        MaintenanceAlert alert = new MaintenanceAlert(UUID.randomUUID(), UUID.randomUUID(), MaintenancePlan.MaintenanceType.OIL_CHANGE,
                vehicleId, "LT 1", fleet, manager, MaintenanceAlert.AlertStatus.DUE, null, null, null, null, null,
                null, null, null, null, null, null, null);
        when(alertPort.findById(alert.getId())).thenReturn(Mono.just(alert));
        UUID otherMaintenance = UUID.randomUUID();
        when(maintenancePort.findById(otherMaintenance)).thenReturn(Mono.just(new Maintenance(otherMaintenance, "x", null, null,
                null, null, null, UUID.randomUUID(), null, null, null)));
        StepVerifier.create(service.resolveAlert(alert.getId(), otherMaintenance)).expectError(IllegalArgumentException.class).verify();
        UUID maintenance = UUID.randomUUID();
        when(maintenancePort.findById(maintenance)).thenReturn(Mono.just(new Maintenance(maintenance, "Oil", null, null,
                null, null, null, vehicleId, null, null, null)));
        StepVerifier.create(service.resolveAlert(alert.getId(), maintenance))
                .assertNext(a -> assertEquals(MaintenanceAlert.AlertStatus.RESOLVED, a.getStatus())).verifyComplete();
        StepVerifier.create(service.resolveAlert(alert.getId(), maintenance)).expectError(PreventiveMaintenanceException.class).verify();
        StepVerifier.create(service.resolveAlert(UUID.randomUUID(), maintenance)).expectError(PreventiveMaintenanceException.class).verify();
        when(alertPort.findActiveByManagerId(manager)).thenReturn(Flux.just(alert));
        when(alertPort.findUrgentByManagerId(manager)).thenReturn(Flux.just(alert));
        when(alertPort.findByVehicleId(vehicleId)).thenReturn(Flux.just(alert));
        when(alertPort.findActiveByFleetId(fleet)).thenReturn(Flux.just(alert));
        StepVerifier.create(service.getAlertById(alert.getId())).expectNext(alert).verifyComplete();
        StepVerifier.create(service.getAlertById(UUID.randomUUID())).expectError(PreventiveMaintenanceException.class).verify();
        StepVerifier.create(service.getActiveAlerts(manager)).expectNext(alert).verifyComplete();
        StepVerifier.create(service.getUrgentAlerts(manager)).expectNext(alert).verifyComplete();
        StepVerifier.create(service.getAlertsByVehicle(vehicleId)).expectNext(alert).verifyComplete();
        StepVerifier.create(service.getAlertsByFleet(fleet)).expectNext(alert).verifyComplete();
    }
}
