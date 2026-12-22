package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.exception.VehicleException;
import com.yowyob.fleet.domain.model.Vehicle;
import com.yowyob.fleet.domain.model.VehicleParameters;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DriverEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.FinancialParameterEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.MaintenanceParameterEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.OperationalParameterEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleIllustrationImageEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FinancialParameterR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.MaintenanceParameterR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.OperationalParameterR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleIllustrationImageR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.mappers.VehicleLocalMapperImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VehiclePersistenceAdapterTest {

    private final VehicleLocalR2dbcRepository vehicles = mock(VehicleLocalR2dbcRepository.class);
    private final FinancialParameterR2dbcRepository financial = mock(FinancialParameterR2dbcRepository.class);
    private final MaintenanceParameterR2dbcRepository maintenance = mock(MaintenanceParameterR2dbcRepository.class);
    private final VehicleIllustrationImageR2dbcRepository gallery = mock(VehicleIllustrationImageR2dbcRepository.class);
    private final DriverR2dbcRepository drivers = mock(DriverR2dbcRepository.class);
    private final OperationalParameterR2dbcRepository operational = mock(OperationalParameterR2dbcRepository.class);
    private final VehiclePersistenceAdapter adapter = new VehiclePersistenceAdapter(vehicles, financial, maintenance,
            gallery, drivers, new VehicleLocalMapperImpl(), operational);

    private final UUID id = UUID.randomUUID();

    @BeforeEach
    void stubSaves() {
        when(vehicles.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(financial.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(maintenance.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(drivers.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(financial.findByVehicleId(any())).thenReturn(Mono.empty());
        when(maintenance.findByVehicleId(any())).thenReturn(Mono.empty());
        when(gallery.findByVehicleId(any())).thenReturn(Flux.empty());
        when(operational.findByVehicleId(any())).thenReturn(Mono.empty());
    }

    private Vehicle vehicle(String plate, String status) {
        return new Vehicle(id, UUID.randomUUID(), UUID.randomUUID(), null, null, plate, "VIN1", "Toyota", "Hilux",
                2020, "MANUAL", "DIESEL", 80.0, 5, 9.5, "white", status, null, null, null, List.of(),
                new VehicleParameters.Financial("INS-1", LocalDate.of(2027, 1, 1), null, null, 10, 0.5f),
                new VehicleParameters.Maintenance(null, LocalDate.of(2026, 12, 1), "OK", 90, "GOOD"),
                null, null, null, null);
    }

    private VehicleLocalEntity entity(String status) {
        VehicleLocalEntity e = new VehicleLocalEntity();
        e.setId(id);
        e.setLicensePlate("LT-1");
        e.setStatus(status);
        e.setTankCapacity(new BigDecimal("80"));
        return e;
    }

    @Test
    void saveNewVehicle_normalizesPlateMarksNewAndSavesParameters() {
        VehicleLocalEntity stored = entity("AVAILABLE");
        when(vehicles.findById(id)).thenReturn(Mono.empty(), Mono.just(stored));

        StepVerifier.create(adapter.saveLocalData(vehicle(" lt 123 ab ", "AVAILABLE")))
                .assertNext(v -> assertEquals(id, v.id()))
                .verifyComplete();

        ArgumentCaptor<VehicleLocalEntity> saved = ArgumentCaptor.forClass(VehicleLocalEntity.class);
        verify(vehicles).save(saved.capture());
        assertTrue(saved.getValue().isNew());
        assertNotNull(saved.getValue().getStatusChangedAt());
        assertEquals("LT 123 AB", saved.getValue().getLicensePlate());

        ArgumentCaptor<FinancialParameterEntity> fin = ArgumentCaptor.forClass(FinancialParameterEntity.class);
        verify(financial).save(fin.capture());
        assertEquals(id, fin.getValue().getVehicleId());
        assertEquals("INS-1", fin.getValue().getInsuranceNumber());
        assertTrue(fin.getValue().isNew());
    }

    @Test
    void saveExistingVehicle_keepsLifecycleAndRetiredStatus() {
        VehicleLocalEntity old = entity("RETIRED");
        old.setStatusReason("sold");
        old.setRetirementType("SALE");
        old.setSalePrice(new BigDecimal("1000"));
        Instant created = Instant.parse("2025-01-01T00:00:00Z");
        old.setCreatedAt(created);
        when(vehicles.findById(id)).thenReturn(Mono.just(old), Mono.just(old));
        FinancialParameterEntity existingFin = new FinancialParameterEntity();
        existingFin.setId(UUID.randomUUID());
        when(financial.findByVehicleId(id)).thenReturn(Mono.just(existingFin));

        StepVerifier.create(adapter.saveLocalData(vehicle("LT-1", "AVAILABLE"))).expectNextCount(1).verifyComplete();

        ArgumentCaptor<VehicleLocalEntity> saved = ArgumentCaptor.forClass(VehicleLocalEntity.class);
        verify(vehicles).save(saved.capture());
        VehicleLocalEntity e = saved.getValue();
        assertFalse(e.isNew());
        assertEquals("RETIRED", e.getStatus());
        assertEquals("sold", e.getStatusReason());
        assertEquals("SALE", e.getRetirementType());
        assertEquals(created, e.getCreatedAt());

        ArgumentCaptor<FinancialParameterEntity> fin = ArgumentCaptor.forClass(FinancialParameterEntity.class);
        verify(financial).save(fin.capture());
        assertEquals(existingFin.getId(), fin.getValue().getId());
        assertFalse(fin.getValue().isNew());
    }

    @Test
    void saveExistingVehicle_statusChangeResetsReason() {
        VehicleLocalEntity old = entity("AVAILABLE");
        old.setStatusReason("ok");
        when(vehicles.findById(id)).thenReturn(Mono.just(old), Mono.just(old));
        StepVerifier.create(adapter.saveLocalData(vehicle("LT-1", "IN_MAINTENANCE"))).expectNextCount(1).verifyComplete();
        ArgumentCaptor<VehicleLocalEntity> saved = ArgumentCaptor.forClass(VehicleLocalEntity.class);
        verify(vehicles).save(saved.capture());
        assertNull(saved.getValue().getStatusReason());
        assertEquals("IN_MAINTENANCE", saved.getValue().getStatus());
    }

    @Test
    void duplicatePlate_mapsToBusinessConflict() {
        when(vehicles.findById(id)).thenReturn(Mono.empty());
        org.mockito.Mockito.doReturn(Mono.error(new DataIntegrityViolationException("dup"))).when(vehicles).save(any());
        StepVerifier.create(adapter.saveLocalData(vehicle("LT-1", "AVAILABLE")))
                .expectError(VehicleException.class).verify();
    }

    @Test
    void getLocalDataById_assemblesAllParameterTables() {
        VehicleLocalEntity e = entity("AVAILABLE");
        e.setAverageFuelConsumption(new BigDecimal("8.5"));
        FinancialParameterEntity f = new FinancialParameterEntity();
        f.setVehicleId(id);
        f.setInsuranceNumber("INS");
        MaintenanceParameterEntity m = new MaintenanceParameterEntity();
        m.setVehicleId(id);
        m.setEngineStatus("OK");
        OperationalParameterEntity o = new OperationalParameterEntity();
        o.setVehicleId(id);
        o.setFuelLevel("HALF");
        o.setCurrentSpeed(new BigDecimal("12.5"));
        o.setOdometerReading(new BigDecimal("1000"));
        VehicleIllustrationImageEntity img = new VehicleIllustrationImageEntity();
        img.setImagePath("/img/1.png");
        when(vehicles.findById(id)).thenReturn(Mono.just(e));
        when(financial.findByVehicleId(id)).thenReturn(Mono.just(f));
        when(maintenance.findByVehicleId(id)).thenReturn(Mono.just(m));
        when(operational.findByVehicleId(id)).thenReturn(Mono.just(o));
        when(gallery.findByVehicleId(id)).thenReturn(Flux.just(img));

        StepVerifier.create(adapter.getLocalDataById(id))
                .assertNext(v -> {
                    assertEquals(80.0, v.tankCapacity());
                    assertEquals(8.5, v.averageFuelConsumption());
                    assertEquals("INS", v.financialParameters().insuranceNumber());
                    assertEquals("OK", v.maintenanceParameters().engineStatus());
                    assertEquals("HALF", v.operationalParameters().fuelLevel());
                    assertEquals(1000f, v.operationalParameters().odometerReading());
                    assertEquals(List.of("/img/1.png"), v.illustrationImages());
                })
                .verifyComplete();
    }

    @Test
    void getLocalDataById_withoutParameters_leavesSubObjectsNull() {
        when(vehicles.findById(id)).thenReturn(Mono.just(entity("AVAILABLE")));
        StepVerifier.create(adapter.getLocalDataById(id))
                .assertNext(v -> {
                    assertNull(v.financialParameters());
                    assertNull(v.maintenanceParameters());
                    assertNull(v.operationalParameters());
                })
                .verifyComplete();
    }

    @Test
    void updateLifecycle_writesAllFieldsOrFailsWhenMissing() {
        VehicleLocalEntity e = entity("AVAILABLE");
        when(vehicles.findById(id)).thenReturn(Mono.just(e));
        StepVerifier.create(adapter.updateLifecycle(id, "RETIRED", "end of life", LocalDate.of(2026, 1, 1),
                        "SCRAP", "broken", BigDecimal.TEN))
                .assertNext(v -> assertEquals("RETIRED", v.status()))
                .verifyComplete();
        assertEquals("SCRAP", e.getRetirementType());
        assertEquals(BigDecimal.TEN, e.getSalePrice());

        when(vehicles.findById(id)).thenReturn(Mono.empty());
        StepVerifier.create(adapter.updateLifecycle(id, "RETIRED", null, null, null, null, null))
                .expectError(VehicleException.class).verify();
    }

    @Test
    void deleteLocalData_softDeletesAndUnlinksDriver() {
        VehicleLocalEntity e = entity("AVAILABLE");
        e.setCurrentDriverId(UUID.randomUUID());
        DriverEntity d = new DriverEntity();
        d.setAssignedVehicleId(id);
        when(vehicles.findById(id)).thenReturn(Mono.just(e));
        when(drivers.findByAssignedVehicleId(id)).thenReturn(Mono.just(d));

        StepVerifier.create(adapter.deleteLocalData(id)).verifyComplete();
        assertNotNull(e.getDeletedAt());
        assertNull(e.getCurrentDriverId());
        assertNull(d.getAssignedVehicleId());
    }

    @Test
    void deleteLocalData_alreadyDeleted_isNotSavedAgain() {
        VehicleLocalEntity e = entity("AVAILABLE");
        e.setDeletedAt(Instant.now());
        when(vehicles.findById(id)).thenReturn(Mono.just(e));
        when(drivers.findByAssignedVehicleId(id)).thenReturn(Mono.empty());
        StepVerifier.create(adapter.deleteLocalData(id)).verifyComplete();
        verify(vehicles, never()).save(any());
    }

    @Test
    void listings_loadFullVehiclesAndSkipDeleted() {
        VehicleLocalEntity alive = entity("AVAILABLE");
        VehicleLocalEntity deleted = entity("AVAILABLE");
        deleted.setId(UUID.randomUUID());
        deleted.setDeletedAt(Instant.now());
        when(vehicles.findById(id)).thenReturn(Mono.just(alive));
        when(vehicles.findAll()).thenReturn(Flux.just(alive, deleted));
        UUID manager = UUID.randomUUID();
        when(vehicles.findAllInAssignedFleets(manager)).thenReturn(Flux.just(alive));
        when(vehicles.findAllByOrganizationAdminId(manager)).thenReturn(Flux.just(alive));

        StepVerifier.create(adapter.getAllVehicles()).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.getVehiclesByManager(manager)).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.getVehiclesByOrganizationAdminId(manager)).expectNextCount(1).verifyComplete();
    }

    @Test
    void updateVehiclePhotos_onlyOverwritesProvidedUrls() {
        VehicleLocalEntity e = entity("AVAILABLE");
        e.setPhotoUrl("old");
        e.setRegistrationPhotoUrl("reg-old");
        when(vehicles.findById(id)).thenReturn(Mono.just(e));
        StepVerifier.create(adapter.updateVehiclePhotos(id, null, "vin", null)).verifyComplete();
        assertEquals("old", e.getPhotoUrl());
        assertEquals("vin", e.getSerialNumberPhotoUrl());
        assertEquals("reg-old", e.getRegistrationPhotoUrl());
    }

    @Test
    void mapper_roundTripsDomainToEntity() {
        VehicleLocalMapperImpl mapper = new VehicleLocalMapperImpl();
        Vehicle v = vehicle("LT-9", "AVAILABLE");
        VehicleLocalEntity e = mapper.toVehicleEntity(v);
        assertEquals("LT-9", e.getLicensePlate());
        assertEquals(0, new BigDecimal("80.0").compareTo(e.getTankCapacity()));
        MaintenanceParameterEntity m = mapper.toMaintenanceEntity(v);
        assertEquals(LocalDate.of(2026, 12, 1), m.getNextMaintenanceAt());
        assertEquals(id, m.getVehicleId());
        assertNull(mapper.toVehicleEntity(null));
        assertNull(mapper.toDomain(null, null, null, List.of()));
        assertEquals("LT-1", mapper.toDomain(entity("AVAILABLE"), null, null, List.of()).licensePlate());
    }
}
