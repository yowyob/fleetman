package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.Coordinates;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.Incident;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DriverEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.IncidentEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.IncidentR2dbcRepository;
import com.yowyob.fleet.infrastructure.mappers.DriverMapperImpl;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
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

class IncidentAndDriverPersistenceAdapterTest {

    // ── Incidents ─────────────────────────────────────────────────────────

    private final IncidentR2dbcRepository incidents = mock(IncidentR2dbcRepository.class);
    private final IncidentPersistenceAdapter incidentAdapter = new IncidentPersistenceAdapter(incidents);
    private final UUID vehicle = UUID.randomUUID();
    private final LocalDateTime when = LocalDateTime.of(2026, 10, 1, 8, 0);

    private IncidentEntity incidentEntity() {
        IncidentEntity e = new IncidentEntity();
        e.setId(UUID.randomUUID());
        e.setType("ACCIDENT");
        e.setSeverity("LOW");
        e.setStatus("RESOLVED");
        e.setResolvedAt(when.plusDays(1));
        e.setVehicleId(vehicle);
        e.setLongitude(11.5);
        e.setLatitude(3.8);
        e.setReport("fixed");
        e.setPoliceReportNumber("PV-1");
        e.setInsuranceClaimNumber("INS-1");
        e.setWitnessName("Ann");
        e.setVehicleImmobilized(true);
        return e;
    }

    @Test
    void saveIncident_roundTripsLocationAndDefaultsStatus() {
        when(incidents.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        Incident in = new Incident(null, Incident.Type.BREAKDOWN, "engine", null, when,
                new Coordinates(11.5, 3.8), new BigDecimal("1000"), "driver", vehicle, "LT-1", null, null);

        StepVerifier.create(incidentAdapter.save(in))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals(Incident.Type.BREAKDOWN, out.getType());
                    assertEquals(Incident.Severity.MEDIUM, out.getSeverity());
                    assertEquals(Incident.Status.REPORTED, out.getStatus());
                    assertEquals(3.8, out.getLocation().latitude());
                })
                .verifyComplete();
        ArgumentCaptor<IncidentEntity> c = ArgumentCaptor.forClass(IncidentEntity.class);
        verify(incidents).save(c.capture());
        assertTrue(c.getValue().isNew());
        assertEquals(11.5, c.getValue().getLongitude());
    }

    @Test
    void incidentFinders_restoreStatusAndOptionalFields() {
        UUID m = UUID.randomUUID();
        IncidentEntity e = incidentEntity();
        when(incidents.findById(e.getId())).thenReturn(Mono.just(e));
        when(incidents.findAll()).thenReturn(Flux.just(e));
        when(incidents.findAllByManagerId(m)).thenReturn(Flux.just(e));
        when(incidents.findByVehicleId(m)).thenReturn(Flux.just(e));
        when(incidents.findByDriverId(m)).thenReturn(Flux.just(e));
        when(incidents.findByTypeAndManagerId("ACCIDENT", m)).thenReturn(Flux.just(e));
        when(incidents.findBySeverityAndManagerId("LOW", m)).thenReturn(Flux.just(e));
        when(incidents.findByStatusAndManagerId("RESOLVED", m)).thenReturn(Flux.just(e));
        when(incidents.findOpenIncidentsByManagerId(m)).thenReturn(Flux.just(e));
        when(incidents.findByDateRangeAndManagerId(when, when, m)).thenReturn(Flux.just(e));

        StepVerifier.create(incidentAdapter.findById(e.getId()))
                .assertNext(i -> {
                    assertEquals(Incident.Status.RESOLVED, i.getStatus());
                    assertEquals("fixed", i.getReport());
                    assertEquals("PV-1", i.getPoliceReportNumber());
                    assertEquals("Ann", i.getWitnessName());
                    assertTrue(i.isVehicleImmobilized());
                })
                .verifyComplete();
        for (Flux<Incident> f : List.of(incidentAdapter.findAll(), incidentAdapter.findAllByManagerId(m),
                incidentAdapter.findByVehicleId(m), incidentAdapter.findByDriverId(m),
                incidentAdapter.findByType(Incident.Type.ACCIDENT, m), incidentAdapter.findBySeverity(Incident.Severity.LOW, m),
                incidentAdapter.findByStatus(Incident.Status.RESOLVED, m), incidentAdapter.findOpenIncidents(m),
                incidentAdapter.findByDateRange(when, when, m))) {
            StepVerifier.create(f).expectNextCount(1).verifyComplete();
        }
    }

    @Test
    void incidentWithoutCoordinatesOrSeverity_mapsToNullLocationAndMedium() {
        IncidentEntity e = incidentEntity();
        e.setLatitude(null);
        e.setSeverity(null);
        e.setStatus(null);
        e.setWitnessName(null);
        when(incidents.findById(e.getId())).thenReturn(Mono.just(e));
        StepVerifier.create(incidentAdapter.findById(e.getId()))
                .assertNext(i -> {
                    assertNull(i.getLocation());
                    assertEquals(Incident.Severity.MEDIUM, i.getSeverity());
                    assertEquals(Incident.Status.REPORTED, i.getStatus());
                })
                .verifyComplete();
    }

    @Test
    void incidentAggregates_delegate() {
        UUID id = UUID.randomUUID();
        when(incidents.countByVehicleId(id)).thenReturn(Mono.just(1L));
        when(incidents.countDriverResponsible(id)).thenReturn(Mono.just(2L));
        when(incidents.countByDriverId(id)).thenReturn(Mono.just(3L));
        when(incidents.getTotalCostByVehicleId(id)).thenReturn(Mono.just(BigDecimal.ONE));
        when(incidents.getTotalCostByDriverId(id)).thenReturn(Mono.just(BigDecimal.TEN));
        when(incidents.existsById(id)).thenReturn(Mono.just(false));
        when(incidents.deleteById(id)).thenReturn(Mono.empty());
        StepVerifier.create(incidentAdapter.countByVehicleId(id)).expectNext(1L).verifyComplete();
        StepVerifier.create(incidentAdapter.countDriverResponsible(id)).expectNext(2L).verifyComplete();
        StepVerifier.create(incidentAdapter.countByDriverId(id)).expectNext(3L).verifyComplete();
        StepVerifier.create(incidentAdapter.getTotalCostByVehicleId(id)).expectNext(BigDecimal.ONE).verifyComplete();
        StepVerifier.create(incidentAdapter.getTotalCostByDriverId(id)).expectNext(BigDecimal.TEN).verifyComplete();
        StepVerifier.create(incidentAdapter.existsById(id)).expectNext(false).verifyComplete();
        StepVerifier.create(incidentAdapter.deleteById(id)).verifyComplete();
    }

    // ── Drivers ───────────────────────────────────────────────────────────

    private final DriverR2dbcRepository drivers = mock(DriverR2dbcRepository.class);
    private final DriverPersistenceAdapter driverAdapter = new DriverPersistenceAdapter(drivers, new DriverMapperImpl());
    private final UUID userId = UUID.randomUUID();

    private DriverEntity driverEntity() {
        DriverEntity e = new DriverEntity();
        e.setUserId(userId);
        e.setStatus("ACTIVE");
        e.setAssignedVehicleId(vehicle);
        return e;
    }

    @Test
    void saveDriver_newOrExisting() {
        when(drivers.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        Driver d = new Driver(userId, UUID.randomUUID(), "LIC-1", "ACTIVE", vehicle, "/p.png", null);

        when(drivers.findById(userId)).thenReturn(Mono.empty());
        StepVerifier.create(driverAdapter.save(d))
                .assertNext(out -> assertEquals("LIC-1", out.licenceNumber())).verifyComplete();
        ArgumentCaptor<DriverEntity> c = ArgumentCaptor.forClass(DriverEntity.class);
        verify(drivers).save(c.capture());
        assertTrue(c.getValue().isNew());

        DriverEntity existing = driverEntity();
        existing.setHireDate(LocalDate.of(2020, 1, 1));
        when(drivers.findById(userId)).thenReturn(Mono.just(existing));
        StepVerifier.create(driverAdapter.save(d)).expectNextCount(1).verifyComplete();
        assertFalse(existing.isNew());
        assertEquals("LIC-1", existing.getLicenceNumber());
        assertEquals(LocalDate.of(2020, 1, 1), existing.getHireDate());
    }

    @Test
    void assignmentUpdates_clearVehicleWhenLeavingFleet() {
        when(drivers.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        DriverEntity e = driverEntity();
        when(drivers.findById(userId)).thenReturn(Mono.just(e));
        UUID v2 = UUID.randomUUID();
        StepVerifier.create(driverAdapter.updateVehicleAssignment(userId, v2)).verifyComplete();
        assertEquals(v2, e.getAssignedVehicleId());
        UUID fleet = UUID.randomUUID();
        StepVerifier.create(driverAdapter.updateFleetAssignment(userId, fleet)).verifyComplete();
        assertEquals(fleet, e.getFleetId());
        assertEquals(v2, e.getAssignedVehicleId());
        StepVerifier.create(driverAdapter.updateFleetAssignment(userId, null)).verifyComplete();
        assertNull(e.getAssignedVehicleId());
    }

    @Test
    void softDelete_marksLeftOnceAndIsIdempotent() {
        when(drivers.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        DriverEntity e = driverEntity();
        when(drivers.findById(userId)).thenReturn(Mono.just(e));
        StepVerifier.create(driverAdapter.softDelete(userId)).verifyComplete();
        assertEquals("LEFT", e.getStatus());
        assertNotNull(e.getDeletedAt());
        assertNotNull(e.getLeftAt());
        assertNull(e.getAssignedVehicleId());

        DriverEntity deleted = driverEntity();
        deleted.setDeletedAt(Instant.now());
        when(drivers.findById(userId)).thenReturn(Mono.just(deleted));
        StepVerifier.create(driverAdapter.softDelete(userId)).verifyComplete();
        verify(drivers, org.mockito.Mockito.times(1)).save(any());
    }

    @Test
    void updateEmployment_keepsHireDateWhenNullAndUnassignsOnLeave() {
        when(drivers.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        DriverEntity e = driverEntity();
        e.setHireDate(LocalDate.of(2021, 5, 1));
        when(drivers.findById(userId)).thenReturn(Mono.just(e));
        StepVerifier.create(driverAdapter.updateEmployment(userId, "ON_LEAVE", null, null, null)).verifyComplete();
        assertEquals(LocalDate.of(2021, 5, 1), e.getHireDate());
        assertEquals(vehicle, e.getAssignedVehicleId());
        StepVerifier.create(driverAdapter.updateEmployment(userId, "LEFT", LocalDate.of(2022, 1, 1),
                LocalDate.of(2026, 1, 1), "resigned")).verifyComplete();
        assertEquals(LocalDate.of(2022, 1, 1), e.getHireDate());
        assertEquals("resigned", e.getLeftReason());
        assertNull(e.getAssignedVehicleId());
    }

    @Test
    void driverFinders_skipDeletedWhereRelevant() {
        DriverEntity alive = driverEntity();
        DriverEntity deleted = driverEntity();
        deleted.setDeletedAt(Instant.now());
        UUID id = UUID.randomUUID();
        when(drivers.findById(userId)).thenReturn(Mono.just(alive));
        when(drivers.findByAssignedVehicleId(vehicle)).thenReturn(Mono.just(alive));
        when(drivers.findByFleetId(id)).thenReturn(Flux.just(alive, deleted));
        when(drivers.findAllByManagerId(id)).thenReturn(Flux.just(alive));
        when(drivers.findAllByOrganizationAdminId(id)).thenReturn(Flux.just(alive));
        when(drivers.findAll()).thenReturn(Flux.just(alive, deleted));

        StepVerifier.create(driverAdapter.findById(userId)).assertNext(d -> assertEquals(userId, d.userId())).verifyComplete();
        StepVerifier.create(driverAdapter.findByAssignedVehicleId(vehicle)).expectNextCount(1).verifyComplete();
        StepVerifier.create(driverAdapter.findAllByFleetId(id)).expectNextCount(1).verifyComplete();
        StepVerifier.create(driverAdapter.findAllByManagerId(id)).expectNextCount(1).verifyComplete();
        StepVerifier.create(driverAdapter.findAllByOrganizationAdminId(id)).expectNextCount(1).verifyComplete();
        StepVerifier.create(driverAdapter.findAll()).expectNextCount(1).verifyComplete();
        verify(drivers, never()).deleteById(any(UUID.class));
    }
}
