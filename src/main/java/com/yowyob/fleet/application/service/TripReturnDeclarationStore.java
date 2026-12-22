package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.model.TripReturnRules.Signal;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Accès à {@code fleet.trip_return_declarations} (migration 081). Heures locales, comme fleet.trips. */
@Component
@RequiredArgsConstructor
public class TripReturnDeclarationStore {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<DetailReturn>> DETAILS = new TypeReference<>() {};
    private static final TypeReference<List<Signal>> SIGNALS = new TypeReference<>() {};

    public static final String PENDING = "PENDING";
    public static final String VALIDATED = "VALIDATED";
    public static final String CORRECTED = "CORRECTED";
    public static final String CORRECTION_REQUESTED = "CORRECTION_REQUESTED";

    private final DatabaseClient db;

    /** Quantité rapportée au retour pour une ligne du manifeste. */
    public record DetailReturn(UUID detailId, Integer returnQuantity) {}

    /** Valeurs retenues par le gestionnaire quand il corrige la déclaration. */
    public record CorrectedValues(LocalDateTime returnedAt, String returnLocation, BigDecimal returnKmIndex,
                                  BigDecimal returnFuelIndex, BigDecimal computedDistanceKm,
                                  BigDecimal computedFuelConsumed, List<DetailReturn> detailReturns) {}

    public record Declaration(UUID id, UUID tripId, int version, UUID declaredBy, LocalDateTime declaredAt,
                              LocalDateTime returnedAt, String returnLocation, BigDecimal returnLat,
                              BigDecimal returnLng, BigDecimal returnKmIndex, BigDecimal returnFuelIndex,
                              String dashboardPhotoUrl, String notes, List<DetailReturn> detailReturns,
                              BigDecimal computedDistanceKm, BigDecimal computedFuelConsumed,
                              BigDecimal gpsDistanceKm, List<Signal> signals, String status, UUID reviewedBy,
                              LocalDateTime reviewedAt, String reviewReason, CorrectedValues correctedValues,
                              LocalDateTime reminderSentAt) {}

    public Mono<Void> insert(Declaration d) {
        var spec = db.sql("""
                INSERT INTO fleet.trip_return_declarations (id, trip_id, version, declared_by, declared_at, returned_at,
                    return_location, return_lat, return_lng, return_km_index, return_fuel_index, dashboard_photo_url,
                    notes, detail_returns, computed_distance_km, computed_fuel_consumed, gps_distance_km, signals, status)
                VALUES (:id, :trip, :version, :by, :declaredAt, :returnedAt, :location, :lat, :lng, :km, :fuel, :photo,
                    :notes, CAST(:details AS jsonb), :distance, :consumed, :gps, CAST(:signals AS jsonb), 'PENDING')
                """)
                .bind("id", d.id()).bind("trip", d.tripId()).bind("version", d.version())
                .bind("by", d.declaredBy()).bind("declaredAt", d.declaredAt()).bind("returnedAt", d.returnedAt())
                .bind("km", d.returnKmIndex()).bind("fuel", d.returnFuelIndex()).bind("photo", d.dashboardPhotoUrl())
                .bind("details", JSON.writeValueAsString(d.detailReturns() != null ? d.detailReturns() : List.of()))
                .bind("signals", JSON.writeValueAsString(d.signals() != null ? d.signals() : List.of()));
        spec = nullable(spec, "location", d.returnLocation(), String.class);
        spec = nullable(spec, "lat", d.returnLat(), BigDecimal.class);
        spec = nullable(spec, "lng", d.returnLng(), BigDecimal.class);
        spec = nullable(spec, "notes", d.notes(), String.class);
        spec = nullable(spec, "distance", d.computedDistanceKm(), BigDecimal.class);
        spec = nullable(spec, "consumed", d.computedFuelConsumed(), BigDecimal.class);
        spec = nullable(spec, "gps", d.gpsDistanceKm(), BigDecimal.class);
        return spec.fetch().rowsUpdated().then();
    }

    /** Déclarations du trajet, la plus récente d'abord. */
    public Flux<Declaration> findByTrip(UUID tripId) {
        return db.sql(SELECT + " WHERE trip_id = :trip ORDER BY version DESC")
                .bind("trip", tripId)
                .map((row, meta) -> map(row))
                .all();
    }

    public Mono<Declaration> findPending(UUID tripId) {
        return db.sql(SELECT + " WHERE trip_id = :trip AND status = 'PENDING' LIMIT 1")
                .bind("trip", tripId)
                .map((row, meta) -> map(row))
                .one();
    }

    public Mono<Integer> nextVersion(UUID tripId) {
        return db.sql("SELECT COALESCE(MAX(version), 0) + 1 AS v FROM fleet.trip_return_declarations WHERE trip_id = :trip")
                .bind("trip", tripId)
                .map((row, meta) -> row.get("v", Integer.class))
                .one()
                .defaultIfEmpty(1);
    }

    /** Décision du gestionnaire sur la déclaration en attente ; 0 si elle n'est plus en attente. */
    public Mono<Long> review(UUID declarationId, String status, UUID reviewer, String reason,
                             CorrectedValues corrected, LocalDateTime at) {
        var spec = db.sql("""
                UPDATE fleet.trip_return_declarations
                SET status = :status, reviewed_by = :reviewer, reviewed_at = :at, review_reason = :reason,
                    corrected_values = CAST(:corrected AS jsonb)
                WHERE id = :id AND status = 'PENDING'
                """)
                .bind("id", declarationId).bind("status", status).bind("reviewer", reviewer).bind("at", at);
        spec = nullable(spec, "reason", reason, String.class);
        spec = nullable(spec, "corrected", corrected != null ? JSON.writeValueAsString(corrected) : null, String.class);
        return spec.fetch().rowsUpdated();
    }

    /**
     * Marque comme rappelés les trajets dont le retour déclaré attend depuis {@code declaredBefore}
     * (un seul rappel par trajet, même après une redéclaration) et renvoie leurs identifiants.
     */
    public Flux<UUID> claimReminders(LocalDateTime declaredBefore, LocalDateTime now) {
        return db.sql("""
                UPDATE fleet.trip_return_declarations d SET reminder_sent_at = :now
                WHERE d.status = 'PENDING' AND d.reminder_sent_at IS NULL AND d.declared_at < :limit
                  AND NOT EXISTS (SELECT 1 FROM fleet.trip_return_declarations o
                                  WHERE o.trip_id = d.trip_id AND o.reminder_sent_at IS NOT NULL)
                  AND EXISTS (SELECT 1 FROM fleet.trips t WHERE t.id = d.trip_id AND t.status = 'RETURN_DECLARED'
                              AND t.deleted_at IS NULL)
                RETURNING d.trip_id
                """)
                .bind("now", now).bind("limit", declaredBefore)
                .map((row, meta) -> row.get("trip_id", UUID.class))
                .all();
    }

    private static final String SELECT = """
            SELECT id, trip_id, version, declared_by, declared_at, returned_at, return_location, return_lat, return_lng,
                   return_km_index, return_fuel_index, dashboard_photo_url, notes, detail_returns::text AS details_json,
                   computed_distance_km, computed_fuel_consumed, gps_distance_km, signals::text AS signals_json, status,
                   reviewed_by, reviewed_at, review_reason, corrected_values::text AS corrected_json, reminder_sent_at
            FROM fleet.trip_return_declarations""";

    private static Declaration map(io.r2dbc.spi.Readable r) {
        return new Declaration(
                r.get("id", UUID.class), r.get("trip_id", UUID.class), r.get("version", Integer.class),
                r.get("declared_by", UUID.class), r.get("declared_at", LocalDateTime.class),
                r.get("returned_at", LocalDateTime.class), r.get("return_location", String.class),
                r.get("return_lat", BigDecimal.class), r.get("return_lng", BigDecimal.class),
                r.get("return_km_index", BigDecimal.class), r.get("return_fuel_index", BigDecimal.class),
                r.get("dashboard_photo_url", String.class), r.get("notes", String.class),
                details(r.get("details_json", String.class)),
                r.get("computed_distance_km", BigDecimal.class), r.get("computed_fuel_consumed", BigDecimal.class),
                r.get("gps_distance_km", BigDecimal.class), signals(r.get("signals_json", String.class)),
                r.get("status", String.class), r.get("reviewed_by", UUID.class),
                r.get("reviewed_at", LocalDateTime.class), r.get("review_reason", String.class),
                corrected(r.get("corrected_json", String.class)), r.get("reminder_sent_at", LocalDateTime.class));
    }

    static List<DetailReturn> details(String json) {
        return json == null || json.isBlank() ? List.of() : JSON.readValue(json, DETAILS);
    }

    static List<Signal> signals(String json) {
        return json == null || json.isBlank() ? List.of() : JSON.readValue(json, SIGNALS);
    }

    static CorrectedValues corrected(String json) {
        return json == null || json.isBlank() || "null".equals(json) ? null : JSON.readValue(json, CorrectedValues.class);
    }

    static String json(Object value) {
        return JSON.writeValueAsString(value);
    }

    private static <T> DatabaseClient.GenericExecuteSpec nullable(DatabaseClient.GenericExecuteSpec spec, String name,
                                                                  T value, Class<T> type) {
        return value != null ? spec.bind(name, value) : spec.bindNull(name, type);
    }
}
