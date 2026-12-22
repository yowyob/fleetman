package com.yowyob.fleet.application.service.integration.suggestion;

import com.yowyob.fleet.application.service.integration.suggestion.SuggestionRules.Check;
import com.yowyob.fleet.application.service.integration.suggestion.SuggestionRules.Mission;
import io.r2dbc.spi.Readable;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Accès à {@code fleet.integration_reassignment_suggestions} (migration 079). Heures locales Africa/Douala. */
@Component
@RequiredArgsConstructor
public class ReassignmentSuggestionStore {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Check>> CHECKS = new TypeReference<>() {};

    private final DatabaseClient db;

    /** Ligne enregistrée ({@code companyId} : entreprise de la flotte, pour le périmètre de l'application). */
    public record Suggestion(UUID id, UUID clientId, UUID tripId, UUID fleetId, UUID companyId,
                             UUID suggestedVehicleId, UUID suggestedDriverId, String reason, BigDecimal confidence,
                             String status, List<Check> checks, LocalDateTime expiresAt, UUID decidedBy,
                             LocalDateTime decidedAt, String decisionNote, String correlationId, LocalDateTime createdAt) {}

    /** Ligne enrichie pour l'écran du gestionnaire (mission, ressources actuelles et proposées, application). */
    public record Detailed(Suggestion suggestion, String missionCode, String missionStatus, String clientName,
                           UUID currentVehicleId, String currentVehiclePlate, UUID currentDriverId, String currentDriverName,
                           String suggestedVehiclePlate, String suggestedDriverName) {}

    /** Flotte et entreprise d'une ressource (entreprise absente si la flotte l'est). */
    public record Owner(UUID fleetId, UUID companyId) {}

    // ── Mission et ressources ────────────────────────────────────────────────

    public Mono<Mission> mission(UUID tripId) {
        return db.sql("""
                        SELECT t.id, t.trip_code, t.fleet_id, f.company_id, t.vehicle_id, t.driver_id, t.status,
                               t.start_date, t.start_time, t.scheduled_return_datetime
                        FROM fleet.trips t LEFT JOIN fleet.fleets f ON f.id = t.fleet_id
                        WHERE t.id = :id AND t.deleted_at IS NULL
                        """)
                .bind("id", tripId)
                .map((r, m) -> new Mission(r.get("id", UUID.class), r.get("trip_code", String.class),
                        r.get("fleet_id", UUID.class), r.get("company_id", UUID.class), r.get("vehicle_id", UUID.class),
                        r.get("driver_id", UUID.class), r.get("status", String.class), r.get("start_date", LocalDate.class),
                        r.get("start_time", LocalTime.class), r.get("scheduled_return_datetime", LocalDateTime.class)))
                .one();
    }

    public Mono<Owner> vehicleOwner(UUID vehicleId) {
        return owner("SELECT v.fleet_id, f.company_id FROM fleet.vehicles v LEFT JOIN fleet.fleets f ON f.id = v.fleet_id "
                + "WHERE v.id = :id AND v.deleted_at IS NULL", vehicleId);
    }

    public Mono<Owner> driverOwner(UUID driverId) {
        return owner("SELECT d.fleet_id, f.company_id FROM fleet.drivers d LEFT JOIN fleet.fleets f ON f.id = d.fleet_id "
                + "WHERE d.user_id = :id AND d.deleted_at IS NULL", driverId);
    }

    private Mono<Owner> owner(String sql, UUID id) {
        return db.sql(sql).bind("id", id)
                .map((r, m) -> new Owner(r.get("fleet_id", UUID.class), r.get("company_id", UUID.class)))
                .one();
    }

    /** Destinataire des notifications : le gestionnaire de la flotte, sinon l'administrateur de l'entreprise. */
    public Mono<UUID> reviewer(UUID fleetId) {
        return db.sql("SELECT COALESCE(manager_id, company_id) AS reviewer FROM fleet.fleets WHERE id = :id")
                .bind("id", fleetId)
                .map((r, m) -> Optional.ofNullable(r.get("reviewer", UUID.class)))
                .one()
                .flatMap(Mono::justOrEmpty);
    }

    /** Plaque du véhicule et nom du chauffeur proposés (pour le message de notification). */
    public Mono<String[]> labels(UUID vehicleId, UUID driverId) {
        return db.sql("""
                        SELECT (SELECT license_plate FROM fleet.vehicles WHERE id = :vehicle) AS plate,
                               (SELECT trim(concat_ws(' ', first_name, last_name)) FROM fleet.users WHERE id = :driver) AS name
                        """)
                .bind("vehicle", vehicleId != null ? vehicleId : new UUID(0, 0))
                .bind("driver", driverId != null ? driverId : new UUID(0, 0))
                .map((r, m) -> new String[]{r.get("plate", String.class), r.get("name", String.class)})
                .one();
    }

    // ── Suggestions ──────────────────────────────────────────────────────────

    public Mono<Void> insert(Suggestion s) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        INSERT INTO fleet.integration_reassignment_suggestions
                            (id, client_id, trip_id, fleet_id, suggested_vehicle_id, suggested_driver_id, reason, confidence,
                             status, checks, expires_at, correlation_id, created_at)
                        VALUES (:id, :client, :trip, :fleet, :vehicle, :driver, :reason, :confidence,
                                :status, CAST(:checks AS jsonb), :expires, :correlation, :created)
                        """)
                .bind("id", s.id()).bind("client", s.clientId()).bind("trip", s.tripId())
                .bind("reason", s.reason()).bind("status", s.status()).bind("checks", json(s.checks()))
                .bind("expires", s.expiresAt()).bind("created", s.createdAt());
        spec = nullable(spec, "fleet", s.fleetId(), UUID.class);
        spec = nullable(spec, "vehicle", s.suggestedVehicleId(), UUID.class);
        spec = nullable(spec, "driver", s.suggestedDriverId(), UUID.class);
        spec = nullable(spec, "confidence", s.confidence(), BigDecimal.class);
        spec = nullable(spec, "correlation", s.correlationId(), String.class);
        return spec.fetch().rowsUpdated().then();
    }

    private static final String SELECT = """
            SELECT s.*, s.checks::text AS checks_json, f.company_id,
                   t.trip_code, t.status AS trip_status, t.vehicle_id AS current_vehicle_id, t.driver_id AS current_driver_id,
                   cv.license_plate AS current_plate, trim(concat_ws(' ', cu.first_name, cu.last_name)) AS current_driver,
                   sv.license_plate AS suggested_plate, trim(concat_ws(' ', su.first_name, su.last_name)) AS suggested_driver,
                   c.name AS client_name
            FROM fleet.integration_reassignment_suggestions s
            JOIN fleet.trips t ON t.id = s.trip_id
            LEFT JOIN fleet.fleets f ON f.id = s.fleet_id
            LEFT JOIN fleet.integration_clients c ON c.id = s.client_id
            LEFT JOIN fleet.vehicles cv ON cv.id = t.vehicle_id
            LEFT JOIN fleet.users cu ON cu.id = t.driver_id
            LEFT JOIN fleet.vehicles sv ON sv.id = s.suggested_vehicle_id
            LEFT JOIN fleet.users su ON su.id = s.suggested_driver_id
            """;

    public Mono<Detailed> find(UUID id) {
        return db.sql(SELECT + " WHERE s.id = :id").bind("id", id).map(ReassignmentSuggestionStore::detailed).one();
    }

    /** Verrouille la suggestion jusqu'à la fin de la transaction appelante (décisions concurrentes). */
    public Mono<Suggestion> lock(UUID id) {
        return db.sql("SELECT s.*, s.checks::text AS checks_json, NULL::uuid AS company_id "
                        + "FROM fleet.integration_reassignment_suggestions s WHERE s.id = :id FOR UPDATE")
                .bind("id", id).map(ReassignmentSuggestionStore::suggestion).one();
    }

    /** Flottes ayant des suggestions qui répondent aux filtres (pour borner la liste au périmètre). */
    public Flux<UUID> fleets(String status, UUID tripId) {
        StringBuilder sql = new StringBuilder("SELECT DISTINCT fleet_id FROM fleet.integration_reassignment_suggestions "
                + "WHERE fleet_id IS NOT NULL");
        if (status != null) sql.append(" AND status = :status");
        if (tripId != null) sql.append(" AND trip_id = :trip");
        DatabaseClient.GenericExecuteSpec spec = db.sql(sql.toString());
        if (status != null) spec = spec.bind("status", status);
        if (tripId != null) spec = spec.bind("trip", tripId);
        return spec.map((r, m) -> r.get("fleet_id", UUID.class)).all();
    }

    public Flux<Detailed> list(Collection<UUID> fleetIds, String status, UUID tripId, int limit) {
        if (fleetIds.isEmpty()) return Flux.empty();
        StringBuilder sql = new StringBuilder(SELECT).append(" WHERE s.fleet_id = ANY(:fleets)");
        if (status != null) sql.append(" AND s.status = :status");
        if (tripId != null) sql.append(" AND s.trip_id = :trip");
        sql.append(" ORDER BY s.created_at DESC, s.id LIMIT ").append(limit);
        DatabaseClient.GenericExecuteSpec spec = db.sql(sql.toString()).bind("fleets", fleetIds.toArray(UUID[]::new));
        if (status != null) spec = spec.bind("status", status);
        if (tripId != null) spec = spec.bind("trip", tripId);
        return spec.map(ReassignmentSuggestionStore::detailed).all();
    }

    /**
     * Expiration paresseuse : les suggestions en attente dont l'échéance est passée deviennent EXPIRED.
     * Mise à jour conditionnelle et idempotente, sûre avec plusieurs instances. {@code id} nul : toutes.
     */
    public Mono<Long> expireDue(UUID id, LocalDateTime now) {
        String sql = "UPDATE fleet.integration_reassignment_suggestions SET status = 'EXPIRED', decided_at = expires_at "
                + "WHERE status = 'PENDING_DECISION' AND expires_at IS NOT NULL AND expires_at <= :now"
                + (id != null ? " AND id = :id" : "");
        DatabaseClient.GenericExecuteSpec spec = db.sql(sql).bind("now", now);
        if (id != null) spec = spec.bind("id", id);
        return spec.fetch().rowsUpdated();
    }

    /** Décision du gestionnaire sur une suggestion encore en attente (0 ligne si elle ne l'est plus). */
    public Mono<Long> decide(UUID id, String status, UUID userId, LocalDateTime now, String note) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        UPDATE fleet.integration_reassignment_suggestions
                        SET status = :status, decided_by = :user, decided_at = :now, decision_note = :note
                        WHERE id = :id AND status = 'PENDING_DECISION'
                        """)
                .bind("status", status).bind("user", userId).bind("now", now).bind("id", id);
        spec = nullable(spec, "note", note, String.class);
        return spec.fetch().rowsUpdated();
    }

    // ── Lecture des lignes ───────────────────────────────────────────────────

    private static Suggestion suggestion(Readable r) {
        return new Suggestion(r.get("id", UUID.class), r.get("client_id", UUID.class), r.get("trip_id", UUID.class),
                r.get("fleet_id", UUID.class), r.get("company_id", UUID.class), r.get("suggested_vehicle_id", UUID.class),
                r.get("suggested_driver_id", UUID.class), r.get("reason", String.class),
                r.get("confidence", BigDecimal.class), r.get("status", String.class),
                checks(r.get("checks_json", String.class)), r.get("expires_at", LocalDateTime.class),
                r.get("decided_by", UUID.class), r.get("decided_at", LocalDateTime.class),
                r.get("decision_note", String.class), r.get("correlation_id", String.class),
                r.get("created_at", LocalDateTime.class));
    }

    private static Detailed detailed(Readable r) {
        return new Detailed(suggestion(r), r.get("trip_code", String.class), r.get("trip_status", String.class),
                r.get("client_name", String.class), r.get("current_vehicle_id", UUID.class),
                r.get("current_plate", String.class), r.get("current_driver_id", UUID.class),
                blankToNull(r.get("current_driver", String.class)), r.get("suggested_plate", String.class),
                blankToNull(r.get("suggested_driver", String.class)));
    }

    static String json(List<Check> checks) {
        return JSON.writeValueAsString(checks);
    }

    static List<Check> checks(String json) {
        if (json == null || json.isBlank()) return List.of();
        return JSON.readValue(json, CHECKS);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static <T> DatabaseClient.GenericExecuteSpec nullable(DatabaseClient.GenericExecuteSpec spec, String name,
                                                                  T value, Class<T> type) {
        return value != null ? spec.bind(name, value) : spec.bindNull(name, type);
    }
}
