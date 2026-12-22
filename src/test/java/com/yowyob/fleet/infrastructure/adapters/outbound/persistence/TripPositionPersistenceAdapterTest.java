package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.TripTracking.PositionPoint;
import com.yowyob.fleet.infrastructure.support.FakeDatabaseClient;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.infrastructure.support.FakeDatabaseClient.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TripPositionPersistenceAdapterTest {

    private final FakeDatabaseClient db = new FakeDatabaseClient();
    private final TripPositionPersistenceAdapter adapter = new TripPositionPersistenceAdapter(db.client());
    private final UUID trip = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();
    private final Instant at = Instant.parse("2026-11-01T10:00:00Z");

    @Test
    void record_acceptedPoint_updatesVehicleAndPrunesHistory() {
        db.rows("WITH upd", List.of(row("n", 1L)));
        StepVerifier.create(adapter.record(trip, vehicle, null, new PositionPoint(3.8, 11.5, null, at), 12.0,
                Duration.ofSeconds(15), 500)).expectNext(true).verifyComplete();

        var insert = db.find("WITH upd");
        assertEquals(at.minusSeconds(15), insert.binds().get("threshold"));
        assertTrue(insert.binds().containsKey("speed"));
        assertNull(insert.binds().get("speed"));
        assertNull(insert.binds().get("driverId"));
        assertEquals(12.0, insert.binds().get("accuracy"));
        assertEquals(vehicle, db.find("UPDATE fleet.vehicles").binds().get("vehicleId"));
        assertEquals(500, db.find("DELETE FROM fleet.trip_positions").binds().get("keep"));
    }

    @Test
    void record_tooCloseToPreviousPoint_isIgnoredWithoutSideEffects() {
        db.rows("WITH upd", List.of(row("n", 0L)));
        StepVerifier.create(adapter.record(trip, vehicle, UUID.randomUUID(), new PositionPoint(3.8, 11.5, 30.0, at), null,
                Duration.ofSeconds(15), 500)).expectNext(false).verifyComplete();
        assertEquals(1, db.executed.size());
    }

    @Test
    void record_withoutVehicle_skipsVehicleUpdate() {
        db.rows("WITH upd", List.of(row("n", 1L)));
        StepVerifier.create(adapter.record(trip, null, null, new PositionPoint(3.8, 11.5, 30.0, at), null,
                Duration.ofSeconds(15), 10)).expectNext(true).verifyComplete();
        assertFalse(db.executed.stream().anyMatch(e -> e.sql().contains("UPDATE fleet.vehicles")));
    }

    @Test
    void lastPositionAndTrack_mapRows() {
        db.rows("SELECT last_position_at FROM", List.of(row("last_position_at", at)))
          .rows("SELECT last_lat", List.of(row("last_lat", 3.8, "last_lng", 11.5, "last_speed", 20.0, "last_position_at", at)))
          .rows("FROM fleet.trip_positions", List.of(
                  row("latitude", 1.0, "longitude", 2.0, "speed_kmh", null, "recorded_at", at),
                  row("latitude", 1.1, "longitude", 2.1, "speed_kmh", 5.0, "recorded_at", at.plusSeconds(30))));

        StepVerifier.create(adapter.lastPositionAt(trip)).expectNext(at).verifyComplete();
        StepVerifier.create(adapter.lastPosition(trip)).expectNext(new PositionPoint(3.8, 11.5, 20.0, at)).verifyComplete();
        StepVerifier.create(adapter.track(trip, 2))
                .expectNext(new PositionPoint(1.0, 2.0, null, at))
                .expectNext(new PositionPoint(1.1, 2.1, 5.0, at.plusSeconds(30)))
                .verifyComplete();
        assertEquals(2, db.last().binds().get("limit"));
    }

    @Test
    void liveTrips_filtersByFleetOnlyWhenGiven_andHandlesMissingPosition() {
        UUID user = UUID.randomUUID();
        UUID fleet = UUID.randomUUID();
        db.rows("FROM fleet.trips t", List.of(
                row("id", trip, "trip_code", "TRJ-1", "status", "DEPARTED", "fleet_id", fleet, "vehicle_id", vehicle,
                        "license_plate", "LT-1", "last_lat", 3.0, "last_lng", 11.0, "last_position_at", at),
                row("id", UUID.randomUUID(), "trip_code", "TRJ-2", "status", "ARRIVED")));

        StepVerifier.create(adapter.liveTrips(user, fleet))
                .assertNext(p -> {
                    assertEquals("TRJ-1", p.tripCode());
                    assertEquals(3.0, p.last().lat());
                })
                .assertNext(p -> assertNull(p.last()))
                .verifyComplete();
        assertTrue(db.last().sql().contains("t.fleet_id = :fleetId"));
        assertEquals(fleet, db.last().binds().get("fleetId"));

        StepVerifier.create(adapter.liveTrips(user, null)).expectNextCount(2).verifyComplete();
        assertFalse(db.last().sql().contains(":fleetId"));
    }

    @Test
    void recentTracks_groupsPointsPerTrip() {
        UUID other = UUID.randomUUID();
        db.rows("ROW_NUMBER", List.of(
                row("trip_id", trip, "latitude", 1.0, "longitude", 1.0, "recorded_at", at),
                row("trip_id", trip, "latitude", 2.0, "longitude", 2.0, "recorded_at", at),
                row("trip_id", other, "latitude", 3.0, "longitude", 3.0, "recorded_at", at)));
        StepVerifier.create(adapter.recentTracks(List.of(trip, other), 5))
                .assertNext(m -> {
                    assertEquals(2, m.get(trip).size());
                    assertEquals(1, m.get(other).size());
                })
                .verifyComplete();
        StepVerifier.create(adapter.recentTracks(List.of(), 5)).expectNext(Map.of()).verifyComplete();
        StepVerifier.create(adapter.recentTracks(null, 5)).expectNext(Map.of()).verifyComplete();
    }
}
