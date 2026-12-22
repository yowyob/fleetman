package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.GeofenceAlert;
import com.yowyob.fleet.domain.ports.out.GeofenceTrackingPersistencePort;
import io.r2dbc.spi.Readable;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.UUID;

/**
 * Liens véhicule ↔ objet Geofence ({@code fleet.geofence_vehicle_links}) et alertes reçues
 * ({@code fleet.geofence_alerts}), migration 087. La clé de dispositif est chiffrée en base.
 */
@Component
@RequiredArgsConstructor
public class GeofenceTrackingPersistenceAdapter implements GeofenceTrackingPersistencePort {

    private static final String LINK_COLUMNS = "l.vehicle_id, l.remote_object_id, l.device_key_enc, l.gps_parameter_id, "
            + "l.speed_parameter_id, l.synced_fleet_id, l.zones_dirty, l.zones_synced_at, l.last_position_at, l.last_error";

    private static final String ALERT_COLUMNS = "a.id, a.remote_alert_id, a.vehicle_id, v.license_plate, a.fleet_id, a.trip_id, "
            + "a.zone_id, a.kind, a.zone_name, a.severity, a.trigger_value, a.message, a.duplicate, a.occurred_at, a.read_at";

    private final DatabaseClient db;
    private final GeofenceDeviceKeyCipher cipher;

    // ── Liens ─────────────────────────────────────────────────────────────────

    @Override
    public Mono<VehicleLink> findLink(UUID vehicleId) {
        return db.sql("SELECT " + LINK_COLUMNS + " FROM fleet.geofence_vehicle_links l WHERE l.vehicle_id = :v")
                .bind("v", vehicleId)
                .map(this::mapLink)
                .one();
    }

    @Override
    public Mono<VehicleLink> findLinkByRemoteObject(String remoteObjectId) {
        return db.sql("SELECT " + LINK_COLUMNS + " FROM fleet.geofence_vehicle_links l WHERE l.remote_object_id = :o")
                .bind("o", remoteObjectId)
                .map(this::mapLink)
                .one();
    }

    @Override
    public Mono<Boolean> insertLink(VehicleLink link) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        INSERT INTO fleet.geofence_vehicle_links (vehicle_id, remote_object_id, device_key_enc, gps_parameter_id,
                            speed_parameter_id, zones_dirty, created_at, tenant_id)
                        SELECT v.id, :object, :key, :gps, :speed, TRUE, now(), v.tenant_id
                        FROM fleet.vehicles v WHERE v.id = :v
                        ON CONFLICT (vehicle_id) DO NOTHING
                        """)
                .bind("v", link.vehicleId())
                .bind("object", link.remoteObjectId())
                .bind("key", cipher.encrypt(link.deviceKey()))
                .bind("gps", link.gpsParameterId());
        spec = link.speedParameterId() != null ? spec.bind("speed", link.speedParameterId()) : spec.bindNull("speed", String.class);
        return spec.fetch().rowsUpdated().map(n -> n > 0);
    }

    @Override
    public Mono<Void> deleteLink(UUID vehicleId) {
        return db.sql("DELETE FROM fleet.geofence_vehicle_links WHERE vehicle_id = :v")
                .bind("v", vehicleId).fetch().rowsUpdated().then();
    }

    @Override
    public Mono<Void> markZonesSynced(UUID vehicleId, UUID fleetId) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        UPDATE fleet.geofence_vehicle_links
                        SET synced_fleet_id = :fleet, zones_dirty = FALSE, zones_synced_at = now(), last_error = NULL
                        WHERE vehicle_id = :v
                        """)
                .bind("v", vehicleId);
        spec = fleetId != null ? spec.bind("fleet", fleetId) : spec.bindNull("fleet", UUID.class);
        return spec.fetch().rowsUpdated().then();
    }

    @Override
    public Mono<Void> markFleetDirty(UUID fleetId) {
        return db.sql("""
                        UPDATE fleet.geofence_vehicle_links SET zones_dirty = TRUE
                        WHERE synced_fleet_id = :fleet
                           OR vehicle_id IN (SELECT v.id FROM fleet.vehicles v WHERE v.fleet_id = :fleet)
                        """)
                .bind("fleet", fleetId)
                .fetch().rowsUpdated().then();
    }

    @Override
    public Flux<VehicleLink> linksOfFleet(UUID fleetId) {
        return db.sql("SELECT " + LINK_COLUMNS + " FROM fleet.geofence_vehicle_links l "
                        + "JOIN fleet.vehicles v ON v.id = l.vehicle_id WHERE v.fleet_id = :fleet AND v.deleted_at IS NULL")
                .bind("fleet", fleetId)
                .map(this::mapLink)
                .all();
    }

    @Override
    public Mono<Void> recordPush(UUID vehicleId, Instant at, String error) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        UPDATE fleet.geofence_vehicle_links
                        SET last_position_at = COALESCE(:at, last_position_at),
                            -- Un envoi réussi n'efface pas une erreur de zones encore en attente.
                            last_error = CASE WHEN CAST(:error AS VARCHAR) IS NULL AND zones_dirty THEN last_error
                                              ELSE CAST(:error AS VARCHAR) END
                        WHERE vehicle_id = :v
                        """)
                .bind("v", vehicleId);
        spec = at != null ? spec.bind("at", LocalDateTime.ofInstant(at, ZoneId.systemDefault()))
                : spec.bindNull("at", LocalDateTime.class);
        spec = error != null ? spec.bind("error", error.length() > 500 ? error.substring(0, 500) : error)
                : spec.bindNull("error", String.class);
        return spec.fetch().rowsUpdated().then();
    }

    @Override
    public Mono<VehicleContext> vehicleContext(UUID vehicleId) {
        return db.sql("SELECT v.id, v.license_plate, v.fleet_id FROM fleet.vehicles v WHERE v.id = :v")
                .bind("v", vehicleId)
                .map((row, meta) -> new VehicleContext(row.get("id", UUID.class), row.get("license_plate", String.class),
                        row.get("fleet_id", UUID.class)))
                .one();
    }

    @Override
    public Mono<UUID> activeTrip(UUID vehicleId) {
        return db.sql("""
                        SELECT t.id FROM fleet.trips t
                        WHERE t.vehicle_id = :v AND t.status IN ('DEPARTED', 'ARRIVED') AND t.deleted_at IS NULL
                        ORDER BY t.start_date DESC NULLS LAST, t.start_time DESC NULLS LAST LIMIT 1
                        """)
                .bind("v", vehicleId)
                .map((row, meta) -> row.get("id", UUID.class))
                .one();
    }

    // ── Alertes ───────────────────────────────────────────────────────────────

    @Override
    public Mono<Boolean> insertAlert(GeofenceAlert a) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        INSERT INTO fleet.geofence_alerts (id, remote_alert_id, vehicle_id, fleet_id, trip_id, zone_id, kind,
                            zone_name, severity, trigger_value, message, duplicate, occurred_at, received_at, tenant_id)
                        SELECT :id, :remote, v.id, :fleet, :trip, :zone, :kind, :zoneName, :severity, :value, :message,
                            :duplicate, :occurred, now(), v.tenant_id
                        FROM fleet.vehicles v WHERE v.id = :v
                        ON CONFLICT (remote_alert_id) DO NOTHING
                        """)
                .bind("id", a.id())
                .bind("remote", a.remoteAlertId())
                .bind("v", a.vehicleId())
                .bind("kind", a.kind().name())
                .bind("message", a.message())
                .bind("duplicate", a.duplicate())
                .bind("occurred", a.occurredAt());
        spec = a.fleetId() != null ? spec.bind("fleet", a.fleetId()) : spec.bindNull("fleet", UUID.class);
        spec = a.tripId() != null ? spec.bind("trip", a.tripId()) : spec.bindNull("trip", UUID.class);
        spec = a.zoneId() != null ? spec.bind("zone", a.zoneId()) : spec.bindNull("zone", UUID.class);
        spec = a.zoneName() != null ? spec.bind("zoneName", a.zoneName()) : spec.bindNull("zoneName", String.class);
        spec = a.severity() != null ? spec.bind("severity", a.severity()) : spec.bindNull("severity", String.class);
        spec = a.triggerValue() != null ? spec.bind("value", a.triggerValue()) : spec.bindNull("value", String.class);
        return spec.fetch().rowsUpdated().map(n -> n > 0);
    }

    @Override
    public Mono<Boolean> hasSimilarSince(UUID vehicleId, GeofenceAlert.Kind kind, String zoneName, LocalDateTime since) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        SELECT EXISTS (SELECT 1 FROM fleet.geofence_alerts a
                            WHERE a.vehicle_id = :v AND a.kind = :kind AND a.occurred_at >= :since
                              AND COALESCE(lower(a.zone_name), '') = COALESCE(lower(CAST(:zone AS VARCHAR)), '')) AS found
                        """)
                .bind("v", vehicleId)
                .bind("kind", kind.name())
                .bind("since", since);
        spec = zoneName != null ? spec.bind("zone", zoneName) : spec.bindNull("zone", String.class);
        return spec.map((row, meta) -> Boolean.TRUE.equals(row.get("found", Boolean.class))).one().defaultIfEmpty(false);
    }

    @Override
    public Flux<GeofenceAlert> alertsVisibleTo(UUID localUserId, UUID fleetId, UUID vehicleId, boolean unreadOnly,
                                               boolean withDuplicates, int limit) {
        StringBuilder sql = new StringBuilder("SELECT " + ALERT_COLUMNS + " FROM fleet.geofence_alerts a "
                + "LEFT JOIN fleet.vehicles v ON v.id = a.vehicle_id WHERE a.fleet_id IN ("
                + FleetZonePersistenceAdapter.VISIBLE_FLEETS + ")");
        if (fleetId != null) sql.append(" AND a.fleet_id = :fleet");
        if (vehicleId != null) sql.append(" AND a.vehicle_id = :vehicle");
        if (unreadOnly) sql.append(" AND a.read_at IS NULL");
        if (!withDuplicates) sql.append(" AND a.duplicate = FALSE");
        sql.append(" ORDER BY a.occurred_at DESC, a.id LIMIT :limit");
        DatabaseClient.GenericExecuteSpec spec = db.sql(sql.toString())
                .bind("uid", localUserId)
                .bind("limit", limit);
        if (fleetId != null) spec = spec.bind("fleet", fleetId);
        if (vehicleId != null) spec = spec.bind("vehicle", vehicleId);
        return spec.map(GeofenceTrackingPersistenceAdapter::mapAlert).all();
    }

    @Override
    public Mono<GeofenceAlert> findAlert(UUID id) {
        return db.sql("SELECT " + ALERT_COLUMNS + " FROM fleet.geofence_alerts a "
                        + "LEFT JOIN fleet.vehicles v ON v.id = a.vehicle_id WHERE a.id = :id")
                .bind("id", id)
                .map(GeofenceTrackingPersistenceAdapter::mapAlert)
                .one();
    }

    @Override
    public Mono<Void> markRead(UUID alertId, UUID userId) {
        return db.sql("UPDATE fleet.geofence_alerts SET read_at = now(), read_by = :u WHERE id = :id AND read_at IS NULL")
                .bind("id", alertId)
                .bind("u", userId)
                .fetch().rowsUpdated().then();
    }

    @Override
    public Mono<Long> markAllRead(UUID localUserId, UUID fleetId) {
        String sql = "UPDATE fleet.geofence_alerts a SET read_at = now(), read_by = :uid WHERE a.read_at IS NULL "
                + "AND a.fleet_id IN (" + FleetZonePersistenceAdapter.VISIBLE_FLEETS + ")"
                + (fleetId != null ? " AND a.fleet_id = :fleet" : "");
        DatabaseClient.GenericExecuteSpec spec = db.sql(sql).bind("uid", localUserId);
        if (fleetId != null) spec = spec.bind("fleet", fleetId);
        return spec.fetch().rowsUpdated();
    }

    // ── Mappage ───────────────────────────────────────────────────────────────

    private VehicleLink mapLink(Readable row) {
        return new VehicleLink(
                row.get("vehicle_id", UUID.class),
                row.get("remote_object_id", String.class),
                cipher.decrypt(row.get("device_key_enc", String.class)),
                row.get("gps_parameter_id", String.class),
                row.get("speed_parameter_id", String.class),
                row.get("synced_fleet_id", UUID.class),
                Boolean.TRUE.equals(row.get("zones_dirty", Boolean.class)),
                instant(row.get("zones_synced_at", LocalDateTime.class)),
                instant(row.get("last_position_at", LocalDateTime.class)),
                row.get("last_error", String.class));
    }

    private static GeofenceAlert mapAlert(Readable row) {
        return new GeofenceAlert(
                row.get("id", UUID.class),
                row.get("remote_alert_id", String.class),
                row.get("vehicle_id", UUID.class),
                row.get("license_plate", String.class),
                row.get("fleet_id", UUID.class),
                row.get("trip_id", UUID.class),
                row.get("zone_id", UUID.class),
                GeofenceAlert.Kind.valueOf(row.get("kind", String.class)),
                row.get("zone_name", String.class),
                row.get("severity", String.class),
                row.get("trigger_value", String.class),
                row.get("message", String.class),
                Boolean.TRUE.equals(row.get("duplicate", Boolean.class)),
                row.get("occurred_at", LocalDateTime.class),
                row.get("read_at", LocalDateTime.class));
    }

    private static Instant instant(LocalDateTime t) {
        return t == null ? null : t.atZone(ZoneId.systemDefault()).toInstant();
    }
}
