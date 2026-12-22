package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.model.TripBlueprint;
import io.r2dbc.spi.Readable;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** Persistance des séries de trajets et des modèles de trajet (migration 083). */
@Component
@RequiredArgsConstructor
public class TripRepeatStore {

    /** Trame en JSON : champs inconnus tolérés (une version future ou un autre module peut en ajouter). */
    static final ObjectMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    public record Template(UUID id, UUID fleetId, String name, TripBlueprint content, UUID sourceTripId,
                           UUID createdBy, LocalDateTime createdAt, LocalDateTime updatedAt, String fleetName) {}

    public record SeriesInfo(UUID id, UUID fleetId, UUID sourceTripId, LocalDateTime createdAt) {}

    public record SeriesTrip(UUID id, String tripCode, String status, LocalDate startDate, LocalTime startTime) {}

    private final DatabaseClient db;

    // ── Périmètre ────────────────────────────────────────────────────────────

    /** Le compte gère-t-il lui-même cette flotte (et non pas seulement en tant qu'admin de l'organisation) ? */
    public Mono<Boolean> managesFleet(UUID localUserId, UUID fleetId) {
        return db.sql("SELECT EXISTS (SELECT 1 FROM fleet.fleets WHERE id = :fleet AND manager_id = :user "
                        + "AND deleted_at IS NULL) AS ok")
                .bind("fleet", fleetId).bind("user", localUserId)
                .map((r, m) -> Boolean.TRUE.equals(r.get("ok", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    /** Flottes visibles : gérées par le compte, ou de son organisation s'il en est l'admin. */
    public Flux<UUID> visibleFleets(UUID localUserId) {
        return db.sql("""
                        SELECT f.id FROM fleet.fleets f
                        WHERE f.deleted_at IS NULL
                          AND (f.manager_id = :user
                               OR (EXISTS (SELECT 1 FROM fleet.platform_admins a WHERE a.user_id = :user)
                                   AND (f.company_id = :user OR f.created_by = :user
                                        OR f.manager_id IN (SELECT m.user_id FROM fleet.fleet_managers m
                                                            WHERE m.created_by_admin_id = :user))))
                        """)
                .bind("user", localUserId)
                .map((r, m) -> r.get("id", UUID.class))
                .all();
    }

    // ── Modèles ──────────────────────────────────────────────────────────────

    private static final String TEMPLATE_SELECT = """
            SELECT t.id, t.fleet_id, t.name, t.content::text AS content_json, t.source_trip_id, t.created_by,
                   t.created_at, t.updated_at, f.name AS fleet_name
            FROM fleet.trip_templates t
            LEFT JOIN fleet.fleets f ON f.id = t.fleet_id
            """;

    public Mono<Template> findTemplate(UUID id) {
        return db.sql(TEMPLATE_SELECT + " WHERE t.id = :id AND t.active")
                .bind("id", id)
                .map((r, m) -> template(r))
                .one();
    }

    public Flux<Template> listTemplates(Collection<UUID> fleetIds) {
        if (fleetIds.isEmpty()) return Flux.empty();
        return db.sql(TEMPLATE_SELECT + " WHERE t.active AND t.fleet_id = ANY(:fleets) ORDER BY lower(t.name)")
                .bind("fleets", fleetIds.toArray(UUID[]::new))
                .map((r, m) -> template(r))
                .all();
    }

    public Mono<Long> countActive(UUID fleetId) {
        return db.sql("SELECT count(*) AS n FROM fleet.trip_templates WHERE fleet_id = :fleet AND active")
                .bind("fleet", fleetId)
                .map((r, m) -> r.get("n", Long.class))
                .one()
                .defaultIfEmpty(0L);
    }

    public Mono<Boolean> nameTaken(UUID fleetId, String name, UUID excludeId) {
        return db.sql("SELECT EXISTS (SELECT 1 FROM fleet.trip_templates WHERE fleet_id = :fleet AND active "
                        + "AND lower(name) = lower(:name) AND id <> :exclude) AS taken")
                .bind("fleet", fleetId).bind("name", name)
                .bind("exclude", excludeId != null ? excludeId : new UUID(0, 0))
                .map((r, m) -> Boolean.TRUE.equals(r.get("taken", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    public Mono<Void> insertTemplate(UUID id, UUID fleetId, String name, TripBlueprint content, UUID sourceTripId,
                                     UUID createdBy) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        INSERT INTO fleet.trip_templates (id, fleet_id, name, content, source_trip_id, created_by)
                        VALUES (:id, :fleet, :name, CAST(:content AS jsonb), :source, :createdBy)
                        """)
                .bind("id", id).bind("fleet", fleetId).bind("name", name)
                .bind("content", json(content)).bind("createdBy", createdBy);
        spec = sourceTripId != null ? spec.bind("source", sourceTripId) : spec.bindNull("source", UUID.class);
        return spec.fetch().rowsUpdated().then();
    }

    public Mono<Void> renameTemplate(UUID id, String name) {
        return db.sql("UPDATE fleet.trip_templates SET name = :name, updated_at = now() WHERE id = :id AND active")
                .bind("id", id).bind("name", name)
                .fetch().rowsUpdated().then();
    }

    /** Suppression logique : le modèle disparaît des listes, son historique reste. */
    public Mono<Void> deactivateTemplate(UUID id) {
        return db.sql("UPDATE fleet.trip_templates SET active = FALSE, updated_at = now() WHERE id = :id")
                .bind("id", id)
                .fetch().rowsUpdated().then();
    }

    // ── Séries ───────────────────────────────────────────────────────────────

    public Mono<Void> insertSeries(UUID id, UUID fleetId, UUID sourceTripId, Map<String, Object> rule, UUID createdBy) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        INSERT INTO fleet.trip_series (id, fleet_id, source_trip_id, rule, created_by)
                        VALUES (:id, :fleet, :source, CAST(:rule AS jsonb), :createdBy)
                        """)
                .bind("id", id).bind("fleet", fleetId).bind("rule", JSON.writeValueAsString(rule))
                .bind("createdBy", createdBy);
        spec = sourceTripId != null ? spec.bind("source", sourceTripId) : spec.bindNull("source", UUID.class);
        return spec.fetch().rowsUpdated().then();
    }

    public Mono<Void> attachToSeries(UUID tripId, UUID seriesId) {
        return db.sql("UPDATE fleet.trips SET series_id = :series WHERE id = :trip")
                .bind("series", seriesId).bind("trip", tripId)
                .fetch().rowsUpdated().then();
    }

    public Mono<UUID> seriesOfTrip(UUID tripId) {
        return db.sql("SELECT series_id FROM fleet.trips WHERE id = :trip AND series_id IS NOT NULL")
                .bind("trip", tripId)
                .map((r, m) -> r.get("series_id", UUID.class))
                .one();
    }

    public Mono<SeriesInfo> findSeries(UUID seriesId) {
        return db.sql("SELECT id, fleet_id, source_trip_id, created_at FROM fleet.trip_series WHERE id = :id")
                .bind("id", seriesId)
                .map((r, m) -> new SeriesInfo(r.get("id", UUID.class), r.get("fleet_id", UUID.class),
                        r.get("source_trip_id", UUID.class), r.get("created_at", LocalDateTime.class)))
                .one();
    }

    public Flux<SeriesTrip> seriesTrips(UUID seriesId) {
        return db.sql("""
                        SELECT id, trip_code, status, start_date, start_time FROM fleet.trips
                        WHERE series_id = :series AND deleted_at IS NULL
                        ORDER BY start_date, start_time
                        """)
                .bind("series", seriesId)
                .map((r, m) -> new SeriesTrip(r.get("id", UUID.class), r.get("trip_code", String.class),
                        r.get("status", String.class), r.get("start_date", LocalDate.class),
                        r.get("start_time", LocalTime.class)))
                .all();
    }

    // ── JSON ─────────────────────────────────────────────────────────────────

    static String json(TripBlueprint content) {
        return JSON.writeValueAsString(content);
    }

    static TripBlueprint blueprint(String json) {
        return JSON.readValue(json, TripBlueprint.class);
    }

    private static Template template(Readable r) {
        return new Template(r.get("id", UUID.class), r.get("fleet_id", UUID.class), r.get("name", String.class),
                blueprint(r.get("content_json", String.class)), r.get("source_trip_id", UUID.class),
                r.get("created_by", UUID.class), r.get("created_at", LocalDateTime.class),
                r.get("updated_at", LocalDateTime.class), r.get("fleet_name", String.class));
    }
}
