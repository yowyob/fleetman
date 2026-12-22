package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.Coordinates;
import com.yowyob.fleet.domain.model.FuelRecharge;
import com.yowyob.fleet.domain.model.Maintenance;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.FuelRechargeEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.MaintenanceEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FuelRechargeR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.MaintenanceR2dbcRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MaintenanceAndFuelPersistenceAdapterTest {

    private final UUID vehicle = UUID.randomUUID();
    private final UUID id = UUID.randomUUID();
    private final LocalDateTime at = LocalDateTime.of(2026, 10, 5, 9, 0);

    // ── Maintenance ───────────────────────────────────────────────────────

    private final MaintenanceR2dbcRepository maintenances = mock(MaintenanceR2dbcRepository.class);
    private final MaintenancePersistenceAdapter maintenanceAdapter = new MaintenancePersistenceAdapter(maintenances);

    private MaintenanceEntity maintenanceEntity(String status) {
        MaintenanceEntity e = new MaintenanceEntity();
        e.setId(id);
        e.setSubject("Oil change");
        e.setVehicleId(vehicle);
        e.setDateTime(at);
        e.setStatus(status);
        e.setUrgent(true);
        e.setMaintenanceType("PREVENTIVE");
        e.setLongitude(11.5);
        e.setLatitude(3.8);
        return e;
    }

    @Test
    void saveMaintenance_newGetsIdAndKeepsWorkflowAndLocation() {
        when(maintenances.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        Maintenance m = new Maintenance(null, "Brakes", new BigDecimal("50000"), at, null, new Coordinates(11.5, 3.8),
                "Garage", vehicle, "LT-1", null, null);
        StepVerifier.create(maintenanceAdapter.save(m))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals("Brakes", out.getSubject());
                    assertEquals(3.8, out.getLocation().latitude());
                    assertEquals(m.getStatus(), out.getStatus());
                })
                .verifyComplete();
        ArgumentCaptor<MaintenanceEntity> c = ArgumentCaptor.forClass(MaintenanceEntity.class);
        verify(maintenances).save(c.capture());
        assertTrue(c.getValue().isNew());
        assertEquals("LT-1", c.getValue().getVehicleRegistration());
    }

    @Test
    void maintenanceStatus_unknownOrMissingDefaultsToCompleted() {
        when(maintenances.findById(id)).thenReturn(Mono.just(maintenanceEntity("ARCHIVED")), Mono.just(maintenanceEntity(null)),
                Mono.just(maintenanceEntity("PLANNED")));
        StepVerifier.create(maintenanceAdapter.findById(id))
                .assertNext(m -> assertEquals(Maintenance.Status.COMPLETED, m.getStatus())).verifyComplete();
        StepVerifier.create(maintenanceAdapter.findById(id))
                .assertNext(m -> assertEquals(Maintenance.Status.COMPLETED, m.getStatus())).verifyComplete();
        StepVerifier.create(maintenanceAdapter.findById(id))
                .assertNext(m -> {
                    assertEquals(Maintenance.Status.PLANNED, m.getStatus());
                    assertTrue(m.isUrgent());
                    assertEquals("PREVENTIVE", m.getMaintenanceType());
                })
                .verifyComplete();
    }

    @Test
    void maintenanceFinders_delegate() {
        UUID other = UUID.randomUUID();
        MaintenanceEntity e = maintenanceEntity("COMPLETED");
        e.setLatitude(null);
        when(maintenances.findAll()).thenReturn(Flux.just(e));
        when(maintenances.findAllByManagerId(other)).thenReturn(Flux.just(e));
        when(maintenances.findByVehicleId(other)).thenReturn(Flux.just(e));
        when(maintenances.findByDriverId(other)).thenReturn(Flux.just(e));
        when(maintenances.findByDateRange(at, at)).thenReturn(Flux.just(e));
        when(maintenances.findForDriver(eq(other), eq(new UUID(0L, 0L)), any())).thenReturn(Flux.just(e));
        when(maintenances.findForDriver(eq(other), eq(vehicle), any())).thenReturn(Flux.just(e, e));
        when(maintenances.countByDriverId(other)).thenReturn(Mono.just(4L));
        when(maintenances.existsById(id)).thenReturn(Mono.just(true));
        when(maintenances.deleteById(id)).thenReturn(Mono.empty());

        for (Flux<Maintenance> f : List.of(maintenanceAdapter.findAll(), maintenanceAdapter.findAllByManagerId(other),
                maintenanceAdapter.findByVehicleId(other), maintenanceAdapter.findByDriverId(other),
                maintenanceAdapter.findByDateRange(at, at), maintenanceAdapter.findForDriver(other, null))) {
            StepVerifier.create(f).assertNext(m -> assertNull(m.getLocation())).verifyComplete();
        }
        StepVerifier.create(maintenanceAdapter.findForDriver(other, vehicle)).expectNextCount(2).verifyComplete();
        StepVerifier.create(maintenanceAdapter.countByDriverId(other)).expectNext(4L).verifyComplete();
        StepVerifier.create(maintenanceAdapter.existsById(id)).expectNext(true).verifyComplete();
        StepVerifier.create(maintenanceAdapter.deleteById(id)).verifyComplete();
    }

    // ── Fuel recharges ────────────────────────────────────────────────────

    private final FuelRechargeR2dbcRepository recharges = mock(FuelRechargeR2dbcRepository.class);
    private final FuelRechargePersistenceAdapter fuelAdapter = new FuelRechargePersistenceAdapter(recharges);

    private FuelRechargeEntity rechargeEntity(String station, BigDecimal odometer) {
        FuelRechargeEntity e = new FuelRechargeEntity();
        e.setId(id);
        e.setQuantity(new BigDecimal("40"));
        e.setPrice(new BigDecimal("30000"));
        e.setRechargeDateTime(at);
        e.setVehicleId(vehicle);
        e.setStationName(station);
        e.setOdometerKm(odometer);
        e.setStationLabel("Akwa");
        e.setReceiptUrl("/r.jpg");
        return e;
    }

    @Test
    void saveRecharge_roundTripsFields() {
        when(recharges.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        FuelRecharge r = new FuelRecharge(null, new BigDecimal("40"), new BigDecimal("30000"), at, new Coordinates(11.5, 3.8),
                FuelRecharge.StationName.TOTAL, vehicle, "LT-1", null, "Driver");
        r.setOdometerKm(new BigDecimal("12000"));
        StepVerifier.create(fuelAdapter.save(r))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals(FuelRecharge.StationName.TOTAL, out.getStationName());
                    assertEquals(new BigDecimal("12000"), out.getOdometerKm());
                    assertEquals(11.5, out.getLocation().longitude());
                })
                .verifyComplete();
    }

    @Test
    void rechargeMapping_unknownStationAndNegativeOdometerAreSanitized() {
        when(recharges.findById(id)).thenReturn(Mono.just(rechargeEntity("ESSO_OLD", new BigDecimal("-1"))),
                Mono.just(rechargeEntity(null, null)));
        StepVerifier.create(fuelAdapter.findById(id))
                .assertNext(r -> {
                    assertEquals(FuelRecharge.StationName.OTHER, r.getStationName());
                    assertNull(r.getOdometerKm());
                    assertEquals("Akwa", r.getStationLabel());
                    assertEquals("/r.jpg", r.getReceiptUrl());
                })
                .verifyComplete();
        StepVerifier.create(fuelAdapter.findById(id)).assertNext(r -> assertNull(r.getStationName())).verifyComplete();
    }

    @Test
    void rechargeFinders_delegate() {
        UUID other = UUID.randomUUID();
        FuelRechargeEntity e = rechargeEntity("SHELL", BigDecimal.TEN);
        when(recharges.findAll()).thenReturn(Flux.just(e));
        when(recharges.findAllByManagerId(other)).thenReturn(Flux.just(e));
        when(recharges.findByVehicleId(other)).thenReturn(Flux.just(e));
        when(recharges.findByDriverId(other)).thenReturn(Flux.just(e));
        when(recharges.findByDateRangeAndManagerId(at, at, other)).thenReturn(Flux.just(e));
        when(recharges.getTotalQuantityByVehicleId(other)).thenReturn(Mono.just(BigDecimal.ONE));
        when(recharges.getTotalCostByVehicleId(other)).thenReturn(Mono.just(BigDecimal.TEN));
        when(recharges.existsById(id)).thenReturn(Mono.just(false));
        when(recharges.deleteById(id)).thenReturn(Mono.empty());
        for (Flux<FuelRecharge> f : List.of(fuelAdapter.findAll(), fuelAdapter.findAllByManagerId(other),
                fuelAdapter.findByVehicleId(other), fuelAdapter.findByDriverId(other), fuelAdapter.findByDateRange(at, at, other))) {
            StepVerifier.create(f).assertNext(r -> assertEquals(FuelRecharge.StationName.SHELL, r.getStationName())).verifyComplete();
        }
        StepVerifier.create(fuelAdapter.getTotalQuantityByVehicleId(other)).expectNext(BigDecimal.ONE).verifyComplete();
        StepVerifier.create(fuelAdapter.getTotalCostByVehicleId(other)).expectNext(BigDecimal.TEN).verifyComplete();
        StepVerifier.create(fuelAdapter.existsById(id)).expectNext(false).verifyComplete();
        StepVerifier.create(fuelAdapter.deleteById(id)).verifyComplete();
    }
}
