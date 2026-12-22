package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.FleetZone;
import com.yowyob.fleet.domain.model.FleetZone.LatLng;
import com.yowyob.fleet.domain.ports.out.FleetZonePersistencePort;
import io.r2dbc.spi.Readable;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Zones des flottes : table {@code fleet.geofence_zones} (migration 087). Seules les lignes avec
 * géométrie ({@code shape} renseigné) sont lues ; celles de l'ancien moteur sont ignorées.
 * Sommets d'un polygone : JSON {@code [[lat,lng],…]} dans {@code vertices}.
 */
@Component
@RequiredArgsConstructor
public class FleetZonePersistenceAdapter implements FleetZonePersistencePort {

    private static final String COLUMNS = "z.id, z.fleet_id, z.manager_id, z.name, z.shape, z.center_lat, z.center_lng, "
            + "z.radius_m, z.vertices, z.alert_on, z.active, z.created_at, z.updated_at";

    /** Flottes gérées par :uid, ou de l'entreprise dont :uid est l'administrateur (mêmes règles qu'AccessScopeService). */
    static final String VISIBLE_FLEETS = """
            SELECT f.id FROM fleet.fleets f
            WHERE f.deleted_at IS NULL AND (
                f.manager_id = :uid
                OR (EXISTS (SELECT 1 FROM fleet.platform_admins pa WHERE pa.user_id = :uid) AND (
                    f.company_id = :uid OR f.created_by = :uid
                    OR f.manager_id IN (SELECT m.user_id FROM fleet.fleet_managers m WHERE m.created_by_admin_id = :uid))))
            """;

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<List<Double>>> RING = new TypeReference<>() {};

    private final DatabaseClient db;

    @Override
    public Mono<FleetZone> insert(FleetZone z) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        INSERT INTO fleet.geofence_zones (id, manager_id, fleet_id, zone_type, name, shape, center_lat, center_lng,
                            radius_m, vertices, alert_on, active, created_at, updated_at, tenant_id)
                        SELECT :id, :manager, f.id, :shape, :name, :shape, :lat, :lng, :radius, :vertices, :alertOn, :active,
                            :created, :updated, f.tenant_id
                        FROM fleet.fleets f WHERE f.id = :fleet
                        """)
                .bind("id", z.id())
                .bind("manager", z.managerId())
                .bind("fleet", z.fleetId())
                .bind("created", z.createdAt())
                .bind("updated", z.updatedAt());
        return bindShape(spec, z).fetch().rowsUpdated().then(findById(z.id()));
    }

    @Override
    public Mono<FleetZone> update(FleetZone z) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        UPDATE fleet.geofence_zones SET zone_type = :shape, name = :name, shape = :shape, center_lat = :lat,
                            center_lng = :lng, radius_m = :radius, vertices = :vertices, alert_on = :alertOn, active = :active,
                            updated_at = :updated
                        WHERE id = :id AND shape IS NOT NULL
                        """)
                .bind("id", z.id())
                .bind("updated", z.updatedAt() != null ? z.updatedAt() : LocalDateTime.now());
        return bindShape(spec, z).fetch().rowsUpdated().then(findById(z.id()));
    }

    private static DatabaseClient.GenericExecuteSpec bindShape(DatabaseClient.GenericExecuteSpec spec, FleetZone z) {
        spec = spec.bind("shape", z.shape().name())
                .bind("name", z.name())
                .bind("alertOn", z.alertOn().name())
                .bind("active", z.active());
        spec = z.centerLat() != null ? spec.bind("lat", z.centerLat()) : spec.bindNull("lat", Double.class);
        spec = z.centerLng() != null ? spec.bind("lng", z.centerLng()) : spec.bindNull("lng", Double.class);
        spec = z.radiusM() != null ? spec.bind("radius", z.radiusM()) : spec.bindNull("radius", Double.class);
        String vertices = z.shape() == FleetZone.Shape.POLYGON ? writeVertices(z.vertices()) : null;
        return vertices != null ? spec.bind("vertices", vertices) : spec.bindNull("vertices", String.class);
    }

    @Override
    public Mono<FleetZone> findById(UUID id) {
        return db.sql("SELECT " + COLUMNS + " FROM fleet.geofence_zones z WHERE z.id = :id AND z.shape IS NOT NULL")
                .bind("id", id)
                .map(FleetZonePersistenceAdapter::map)
                .one();
    }

    @Override
    public Flux<FleetZone> findByFleet(UUID fleetId) {
        return db.sql("SELECT " + COLUMNS + " FROM fleet.geofence_zones z WHERE z.fleet_id = :fleet AND z.shape IS NOT NULL "
                        + "ORDER BY z.created_at, z.id")
                .bind("fleet", fleetId)
                .map(FleetZonePersistenceAdapter::map)
                .all();
    }

    @Override
    public Flux<FleetZone> findVisibleTo(UUID localUserId) {
        return db.sql("SELECT " + COLUMNS + " FROM fleet.geofence_zones z WHERE z.shape IS NOT NULL AND z.fleet_id IN ("
                        + VISIBLE_FLEETS + ") ORDER BY z.fleet_id, z.created_at, z.id")
                .bind("uid", localUserId)
                .map(FleetZonePersistenceAdapter::map)
                .all();
    }

    @Override
    public Mono<Boolean> nameTaken(UUID fleetId, String name, UUID exceptId) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        SELECT EXISTS (SELECT 1 FROM fleet.geofence_zones z WHERE z.fleet_id = :fleet AND z.shape IS NOT NULL
                            AND lower(z.name) = lower(:name) AND (CAST(:except AS UUID) IS NULL OR z.id <> :except)) AS taken
                        """)
                .bind("fleet", fleetId)
                .bind("name", name);
        spec = exceptId != null ? spec.bind("except", exceptId) : spec.bindNull("except", UUID.class);
        return spec.map((row, meta) -> Boolean.TRUE.equals(row.get("taken", Boolean.class))).one().defaultIfEmpty(false);
    }

    @Override
    public Mono<Void> delete(UUID id) {
        return db.sql("DELETE FROM fleet.geofence_zones WHERE id = :id AND shape IS NOT NULL")
                .bind("id", id)
                .fetch().rowsUpdated().then();
    }

    // ── Mappage ───────────────────────────────────────────────────────────────

    static FleetZone map(Readable row) {
        FleetZone.Shape shape = FleetZone.Shape.valueOf(row.get("shape", String.class));
        String alertOn = row.get("alert_on", String.class);
        return new FleetZone(
                row.get("id", UUID.class),
                row.get("fleet_id", UUID.class),
                row.get("manager_id", UUID.class),
                row.get("name", String.class),
                shape,
                row.get("center_lat", Double.class),
                row.get("center_lng", Double.class),
                row.get("radius_m", Double.class),
                readVertices(row.get("vertices", String.class)),
                alertOn == null ? FleetZone.AlertOn.EXIT : FleetZone.AlertOn.valueOf(alertOn),
                !Boolean.FALSE.equals(row.get("active", Boolean.class)),
                row.get("created_at", LocalDateTime.class),
                row.get("updated_at", LocalDateTime.class));
    }

    static String writeVertices(List<LatLng> vertices) {
        if (vertices == null) return null;
        List<List<Double>> ring = new ArrayList<>(vertices.size());
        for (LatLng v : vertices) ring.add(List.of(v.lat(), v.lng()));
        return JSON.writeValueAsString(ring);
    }

    static List<LatLng> readVertices(String json) {
        if (json == null || json.isBlank()) return List.of();
        List<List<Double>> ring = JSON.readValue(json, RING);
        List<LatLng> out = new ArrayList<>(ring.size());
        for (List<Double> p : ring) {
            if (p != null && p.size() >= 2) out.add(new LatLng(p.get(0), p.get(1)));
        }
        return List.copyOf(out);
    }
}
