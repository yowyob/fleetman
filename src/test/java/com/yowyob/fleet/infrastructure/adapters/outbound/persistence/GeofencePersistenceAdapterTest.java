package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.GeofenceZone;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.GeofenceEventEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.GeofenceZoneEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.GeofenceEventR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.GeofenceR2dbcRepository;
import com.yowyob.fleet.infrastructure.mappers.GeofenceMapperImpl;
import com.yowyob.fleet.infrastructure.support.FakeDatabaseClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.yowyob.fleet.infrastructure.support.FakeDatabaseClient.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GeofencePersistenceAdapterTest {

    private final GeofenceR2dbcRepository zones = mock(GeofenceR2dbcRepository.class);
    private final GeofenceEventR2dbcRepository events = mock(GeofenceEventR2dbcRepository.class);
    private final FakeDatabaseClient db = new FakeDatabaseClient();
    private final GeofencePersistenceAdapter adapter =
            new GeofencePersistenceAdapter(zones, events, new GeofenceMapperImpl(), db.client());
    private final UUID id = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();

    private GeofenceZoneEntity entity() {
        GeofenceZoneEntity e = new GeofenceZoneEntity();
        e.setId(id);
        e.setManagerId(manager);
        e.setZoneType("c");
        return e;
    }

    @Test
    void saveZone_marksEntityNewAndMapsBack() {
        when(zones.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        GeofenceZone zone = new GeofenceZone(id, null, manager, "Depot", null, "c", 3.8, 11.5, 100.0, false, null, null,
                List.of("MONDAY"), false, null, null, null, true, null, null, List.of());
        StepVerifier.create(adapter.saveZone(zone))
                .assertNext(z -> {
                    assertEquals(id, z.id());
                    assertEquals("c", z.zoneType());
                    assertEquals(manager, z.managerId());
                })
                .verifyComplete();
        ArgumentCaptor<GeofenceZoneEntity> c = ArgumentCaptor.forClass(GeofenceZoneEntity.class);
        verify(zones).save(c.capture());
        assertTrue(c.getValue().isNew());
    }

    @Test
    void zoneFinders_mapEntities() {
        UUID fleet = UUID.randomUUID();
        when(zones.findById(id)).thenReturn(Mono.just(entity()));
        when(zones.findAllByFleetId(fleet)).thenReturn(Flux.just(entity()));
        when(zones.findByManagerId(manager)).thenReturn(Flux.just(entity(), entity()));
        when(zones.deleteById(id)).thenReturn(Mono.empty());
        StepVerifier.create(adapter.findById(id)).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.findByFleetId(fleet)).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.findByManagerId(manager)).expectNextCount(2).verifyComplete();
        StepVerifier.create(adapter.deleteById(id)).verifyComplete();
    }

    @Test
    void saveEvent_storesUnreadInfoEvent() {
        when(events.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        UUID vehicle = UUID.randomUUID();
        StepVerifier.create(adapter.saveEvent(vehicle, id, "ENTRY")).verifyComplete();
        ArgumentCaptor<GeofenceEventEntity> c = ArgumentCaptor.forClass(GeofenceEventEntity.class);
        verify(events).save(c.capture());
        assertEquals("ENTRY", c.getValue().getType());
        assertEquals("INFO", c.getValue().getSeverity());
        assertFalse(c.getValue().getIsRead());
        assertEquals(vehicle, c.getValue().getVehicleId());
    }

    @Test
    void findEventsWithFilters_onlyAddsGivenFilters() {
        Instant ts = Instant.now();
        db.rows("geofence_events", List.of(row("id", id, "type", "EXIT", "timestamp", ts, "is_read", true)));
        UUID vehicle = UUID.randomUUID();
        StepVerifier.create(adapter.findEventsWithFilters(vehicle, null, "EXIT", LocalDate.of(2026, 11, 1)))
                .assertNext(e -> assertEquals("EXIT", e.getType()))
                .verifyComplete();
        String sql = db.last().sql();
        assertTrue(sql.contains("vehicle_id = :vehicleId"));
        assertFalse(sql.contains("zone_id"));
        assertTrue(sql.contains("DATE(timestamp) = :date"));
        assertEquals(vehicle, db.last().binds().get("vehicleId"));

        StepVerifier.create(adapter.findEventsWithFilters(null, id, null, null)).expectNextCount(1).verifyComplete();
        assertEquals(id, db.last().binds().get("zoneId"));
        assertFalse(db.last().sql().contains("vehicle_id"));
    }

    @Test
    void linkZoneToFleetManager_usesLatestFleet() {
        UUID fleet = UUID.randomUUID();
        db.rows("SELECT id FROM fleet.fleets", List.of(row("id", fleet)));
        StepVerifier.create(adapter.linkZoneToFleetManager(manager, id)).verifyComplete();
        assertEquals(fleet, db.find("UPDATE fleet.geofence_zones").binds().get("fleetId"));
    }

    @Test
    void linkZoneToFleetManager_failsWithoutFleetOrWhenZoneMissing() {
        StepVerifier.create(adapter.linkZoneToFleetManager(manager, id)).expectError(IllegalStateException.class).verify();

        FakeDatabaseClient db2 = new FakeDatabaseClient()
                .rows("SELECT id FROM fleet.fleets", List.of(row("id", UUID.randomUUID())))
                .updated("UPDATE fleet.geofence_zones", 0);
        GeofencePersistenceAdapter a2 = new GeofencePersistenceAdapter(zones, events, new GeofenceMapperImpl(), db2.client());
        StepVerifier.create(a2.linkZoneToFleetManager(manager, id)).expectError(RuntimeException.class).verify();
    }

    @Test
    void findAlertsByManager_paginates() {
        db.rows("INNER JOIN fleet.vehicles", List.of(row("id", id, "speed", 90.0, "dwell_time_minutes", 5, "severity", "HIGH")));
        StepVerifier.create(adapter.findAlertsByManager(manager, 2, 10))
                .assertNext(e -> {
                    assertEquals(90.0, e.getSpeed());
                    assertEquals("HIGH", e.getSeverity());
                })
                .verifyComplete();
        assertEquals(20, db.last().binds().get("offset"));
        assertEquals(10, db.last().binds().get("limit"));
    }
}
