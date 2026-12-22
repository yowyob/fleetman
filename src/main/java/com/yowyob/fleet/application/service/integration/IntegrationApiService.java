package com.yowyob.fleet.application.service.integration;

import com.yowyob.fleet.application.service.IncidentCaseService;
import com.yowyob.fleet.application.service.KpiService;
import com.yowyob.fleet.application.service.TripAvailabilityService;
import com.yowyob.fleet.domain.exception.IntegrationException;
import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.model.Incident;
import com.yowyob.fleet.domain.model.KpiSnapshot;
import com.yowyob.fleet.domain.ports.in.ManageIncidentUseCase;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Opérations de l'API d'intégration adossées aux services FleetMan existants.
 *
 * <p>Chaque lecture est bornée aux entreprises qui ont autorisé l'application ({@code companies}).
 * Les données personnelles des chauffeurs se limitent à ce qu'une affectation demande (prénom et
 * initiale du nom, catégories de permis). Les créneaux sont exprimés en heure du Cameroun avec leur
 * décalage, les instants en UTC.
 */
@Service
@RequiredArgsConstructor
public class IntegrationApiService {

    public static final ZoneId ZONE = ZoneId.of("Africa/Douala");
    public static final int DEFAULT_SIZE = 50;
    public static final int MAX_SIZE = 200;
    private static final int MAX_POSITIONS = 5000;

    private final DatabaseClient db;
    private final TripAvailabilityService availabilityService;
    private final ManageIncidentUseCase incidents;
    private final KpiService kpis;
    private final MissionReferenceStore references;

    // ── Vues publiées (forme du contrat fleetman-integration-api.v1) ─────────

    public record PageOf<T>(int page, int size, long totalItems, List<T> items) {}

    public record FleetView(UUID id, String name, UUID companyId, long vehicleCount) {}

    public record PositionView(double lat, double lng, Double speedKmh, Instant at) {}

    public record VehicleView(UUID id, UUID fleetId, String licensePlate, String vehicleType, String requiredLicenseCategory,
                              String brand, String model, String status, UUID currentDriverId, PositionView lastPosition) {}

    public record DriverView(UUID id, UUID fleetId, String displayName, List<String> licenseCategories, String status,
                             boolean onActiveMission) {}

    public record AvailableVehicle(UUID id, UUID fleetId, String licensePlate, String vehicleType,
                                   String requiredLicenseCategory, UUID reservedForDriverId) {}

    public record AvailableDriver(UUID id, UUID fleetId, String displayName, UUID reservedForVehicleId) {}

    public record AvailabilityView(OffsetDateTime from, OffsetDateTime to, List<AvailableVehicle> vehicles,
                                   List<AvailableDriver> drivers, int unavailableVehicles, int unavailableDrivers) {}

    public record StopView(UUID id, int sequence, String type, String location, OffsetDateTime plannedArrival, String status,
                           Instant arrivedAt, Instant completedAt, String failureReason, Integer delayMinutes) {}

    public record MissionView(UUID id, String code, UUID fleetId, UUID vehicleId, String vehiclePlate, UUID driverId,
                              String status, boolean interrupted, String object, OffsetDateTime scheduledStart,
                              OffsetDateTime scheduledReturn, Instant departedAt, Instant arrivedAt, Instant completedAt,
                              BigDecimal distanceKm, List<StopView> stops, List<ExternalReference> references,
                              UUID assignmentRequestId) {}

    public record MissionPositions(UUID missionId, List<PositionView> positions) {}

    public record IncidentView(UUID id, String type, String severity, String status, boolean isCritical, UUID vehicleId,
                               String vehiclePlate, UUID driverId, UUID missionId, boolean missionInterrupted,
                               boolean vehicleImmobilized, Instant occurredAt, Instant declaredAt, Instant resolvedAt) {}

    public record KpiView(UUID fleetId, String periodType, LocalDate periodStart, LocalDate periodEnd, BigDecimal totalKm,
                          Integer totalTrips, BigDecimal availabilityRate, BigDecimal costPerKm, BigDecimal fuelPer100Km,
                          Integer totalIncidents, BigDecimal incidentRate, BigDecimal avgDriverScore, Instant calculatedAt) {}

    public record IncidentInput(String type, String severity, UUID vehicleId, UUID driverId, String description,
                                OffsetDateTime occurredAt, Double latitude, Double longitude, String locationLabel,
                                Boolean vehicleDrivable, String source) {}

    /** Application appelante : entreprises autorisées et nom (pour tracer la déclaration). */
    public record Caller(String name, Set<UUID> companies) {}

    // ── Flottes, véhicules, chauffeurs ───────────────────────────────────────

    public Flux<FleetView> fleets(Set<UUID> companies) {
        if (companies.isEmpty()) return Flux.empty();
        return db.sql("""
                        SELECT f.id, f.name, f.company_id,
                               (SELECT count(*) FROM fleet.vehicles v WHERE v.fleet_id = f.id AND v.deleted_at IS NULL) AS vc
                        FROM fleet.fleets f
                        WHERE f.deleted_at IS NULL AND f.company_id = ANY(:companies)
                        ORDER BY f.name
                        """)
                .bind("companies", array(companies))
                .map((r, m) -> new FleetView(r.get("id", UUID.class), r.get("name", String.class),
                        r.get("company_id", UUID.class), number(r.get("vc", Long.class))))
                .all();
    }

    private static final String VEHICLE_SELECT = """
            SELECT v.id, v.fleet_id, v.license_plate, v.brand, v.model, v.status, v.current_driver_id,
                   vt.code AS vehicle_type, vt.required_license_category AS category,
                   v.last_lat, v.last_lng, v.last_speed, v.last_position_at, count(*) OVER () AS total
            FROM fleet.vehicles v
            JOIN fleet.fleets f ON f.id = v.fleet_id AND f.deleted_at IS NULL
            LEFT JOIN fleet.vehicle_types vt ON vt.id = v.vehicle_type_id
            WHERE v.deleted_at IS NULL AND f.company_id = ANY(:companies)
            """;

    public Mono<PageOf<VehicleView>> vehicles(Set<UUID> companies, UUID fleetId, String status, int page, int size) {
        return authorizeFleet(companies, fleetId).then(Mono.defer(() -> {
            Query q = new Query(VEHICLE_SELECT).bind("companies", array(companies));
            if (fleetId != null) q.and("v.fleet_id = :fleet", "fleet", fleetId);
            if (status != null) q.and("v.status = :status", "status", status);
            return q.page("ORDER BY v.license_plate", page, size, this::vehicle);
        }));
    }

    public Mono<VehicleView> vehicle(Set<UUID> companies, UUID vehicleId) {
        return new Query(VEHICLE_SELECT).bind("companies", array(companies)).and("v.id = :id", "id", vehicleId)
                .rows(this::vehicle).next()
                .switchIfEmpty(Mono.defer(() -> denyOrMissing("SELECT f.company_id FROM fleet.vehicles v "
                        + "LEFT JOIN fleet.fleets f ON f.id = v.fleet_id WHERE v.id = :id AND v.deleted_at IS NULL",
                        vehicleId, "Véhicule")));
    }

    public Mono<PageOf<DriverView>> drivers(Set<UUID> companies, UUID fleetId, int page, int size) {
        return authorizeFleet(companies, fleetId).then(Mono.defer(() -> {
            Query q = new Query("""
                    SELECT d.user_id, d.fleet_id, u.first_name, u.last_name, d.status, lic.license_categories,
                           EXISTS (SELECT 1 FROM fleet.driver_absences a WHERE a.driver_id = d.user_id
                                   AND a.cancelled_at IS NULL AND CURRENT_DATE BETWEEN a.start_date AND a.end_date) AS absent,
                           EXISTS (SELECT 1 FROM fleet.trips t WHERE t.driver_id = d.user_id AND t.deleted_at IS NULL
                                   AND t.status IN ('DEPARTED', 'ARRIVED')) AS on_mission,
                           count(*) OVER () AS total
                    FROM fleet.drivers d
                    JOIN fleet.fleets f ON f.id = d.fleet_id AND f.deleted_at IS NULL
                    JOIN fleet.users u ON u.id = d.user_id
                    LEFT JOIN LATERAL (
                        SELECT doc.license_categories FROM fleet.documents doc
                        WHERE doc.target_type = 'DRIVER' AND doc.target_id = d.user_id AND doc.doc_type = 'DRIVING_LICENSE'
                          AND doc.is_current AND doc.review_status = 'APPROVED'
                        ORDER BY doc.created_at DESC LIMIT 1) lic ON TRUE
                    WHERE d.deleted_at IS NULL AND f.company_id = ANY(:companies)
                    """).bind("companies", array(companies));
            if (fleetId != null) q.and("d.fleet_id = :fleet", "fleet", fleetId);
            return q.page("ORDER BY u.last_name, u.first_name, d.user_id", page, size, r -> {
                String dbStatus = r.get("status", String.class);
                String status = "LEFT".equals(dbStatus) ? "LEFT"
                        : Boolean.TRUE.equals(r.get("absent", Boolean.class)) ? "ABSENT" : "ACTIVE";
                return new DriverView(r.get("user_id", UUID.class), r.get("fleet_id", UUID.class),
                        displayName(r.get("first_name", String.class), r.get("last_name", String.class)),
                        categories(r.get("license_categories", String.class)), status,
                        Boolean.TRUE.equals(r.get("on_mission", Boolean.class)));
            });
        }));
    }

    // ── Disponibilités ───────────────────────────────────────────────────────

    public Mono<AvailabilityView> availability(Set<UUID> companies, OffsetDateTime from, OffsetDateTime to,
                                               UUID fleetId, UUID vehicleId, UUID driverId) {
        if (from == null || to == null || !to.isAfter(from)) {
            return Mono.error(IntegrationException.invalidSlot());
        }
        LocalDateTime start = local(from);
        LocalDateTime end = local(to);
        // Flotte visée : celle donnée, sinon celle du véhicule ou du chauffeur, sinon toutes les flottes autorisées.
        Mono<List<UUID>> targetFleets = Mono.zip(
                        resourceFleet(companies, "SELECT v.fleet_id AS fleet, f.company_id FROM fleet.vehicles v "
                                + "LEFT JOIN fleet.fleets f ON f.id = v.fleet_id WHERE v.id = :id AND v.deleted_at IS NULL",
                                vehicleId, "Véhicule"),
                        resourceFleet(companies, "SELECT d.fleet_id AS fleet, f.company_id FROM fleet.drivers d "
                                + "LEFT JOIN fleet.fleets f ON f.id = d.fleet_id WHERE d.user_id = :id AND d.deleted_at IS NULL",
                                driverId, "Chauffeur"))
                .flatMap(pinned -> {
                    if (fleetId != null) return authorizeFleet(companies, fleetId).thenReturn(List.of(fleetId));
                    UUID fromResource = pinned.getT1().or(pinned::getT2).orElse(null);
                    if (fromResource != null) return Mono.just(List.of(fromResource));
                    return fleets(companies).map(FleetView::id).collectList();
                });
        return targetFleets.flatMapMany(Flux::fromIterable)
                .concatMap(fleet -> fleetManager(fleet).flatMap(manager -> availabilityService.find(manager,
                        new TripAvailabilityService.Query(start, end, fleet, vehicleId, driverId, null))))
                .collectList()
                .map(results -> {
                    List<AvailableVehicle> vehicles = new ArrayList<>();
                    List<AvailableDriver> drivers = new ArrayList<>();
                    int busyVehicles = 0;
                    int busyDrivers = 0;
                    for (TripAvailabilityService.Availability a : results) {
                        a.vehicles().forEach(v -> vehicles.add(new AvailableVehicle(v.id(), v.fleetId(), v.licensePlate(),
                                v.vehicleType(), v.requiredLicenseCategory(), v.reservedForDriverId())));
                        a.drivers().forEach(d -> drivers.add(new AvailableDriver(d.id(), d.fleetId(),
                                displayName(d.firstName(), d.lastName()), d.reservedForVehicleId())));
                        busyVehicles += a.unavailableVehicles();
                        busyDrivers += a.unavailableDrivers();
                    }
                    return new AvailabilityView(from, to, vehicles, drivers, busyVehicles, busyDrivers);
                });
    }

    // ── Missions ─────────────────────────────────────────────────────────────

    private static final String MISSION_SELECT = """
            SELECT t.id, t.trip_code, t.fleet_id, t.vehicle_id, v.license_plate, t.driver_id, t.status,
                   t.interrupted_at, t.resumed_at, t.mission_object, t.start_date, t.start_time,
                   t.scheduled_return_datetime, t.departure_registered_at, t.arrived_at, t.return_registered_at,
                   COALESCE(t.computed_distance_km, t.distance_km) AS distance, count(*) OVER () AS total
            FROM fleet.trips t
            JOIN fleet.fleets f ON f.id = t.fleet_id
            LEFT JOIN fleet.vehicles v ON v.id = t.vehicle_id
            WHERE t.deleted_at IS NULL AND f.company_id = ANY(:companies)
            """;

    public Mono<PageOf<MissionView>> missions(Set<UUID> companies, UUID fleetId, String status, LocalDate from,
                                              LocalDate to, int page, int size) {
        return authorizeFleet(companies, fleetId).then(Mono.defer(() -> {
            Query q = new Query(MISSION_SELECT).bind("companies", array(companies));
            if (fleetId != null) q.and("t.fleet_id = :fleet", "fleet", fleetId);
            if (status != null) q.and("t.status = :status", "status", status);
            if (from != null) q.and("t.start_date >= :from", "from", from);
            if (to != null) q.and("t.start_date <= :to", "to", to);
            return q.page("ORDER BY t.start_date DESC, t.start_time DESC, t.id", page, size, IntegrationApiService::mission)
                    .flatMap(p -> withDetails(p.items()).map(items -> new PageOf<>(p.page(), p.size(), p.totalItems(), items)));
        }));
    }

    public Mono<MissionView> mission(Set<UUID> companies, UUID missionId) {
        return new Query(MISSION_SELECT).bind("companies", array(companies)).and("t.id = :id", "id", missionId)
                .rows(IntegrationApiService::mission).collectList()
                .flatMap(list -> list.isEmpty() ? denyOrMissing(MISSION_OWNER, missionId, "Mission")
                        : withDetails(list).map(l -> l.get(0)));
    }

    private static final String MISSION_OWNER = "SELECT f.company_id FROM fleet.trips t "
            + "LEFT JOIN fleet.fleets f ON f.id = t.fleet_id WHERE t.id = :id AND t.deleted_at IS NULL";

    public Mono<MissionPositions> positions(Set<UUID> companies, UUID missionId, OffsetDateTime since) {
        return owner(MISSION_OWNER, missionId, "Mission", companies)
                .then(Mono.defer(() -> {
                    // Les plus récents d'abord pour borner le volume, puis remis dans l'ordre chronologique.
                    String sql = "SELECT latitude, longitude, speed_kmh, recorded_at FROM fleet.trip_positions "
                            + "WHERE trip_id = :id" + (since != null ? " AND recorded_at > :since" : "")
                            + " ORDER BY recorded_at DESC LIMIT " + MAX_POSITIONS;
                    DatabaseClient.GenericExecuteSpec spec = db.sql(sql).bind("id", missionId);
                    if (since != null) spec = spec.bind("since", since);
                    return spec.map((r, m) -> new PositionView(r.get("latitude", Double.class), r.get("longitude", Double.class),
                                    r.get("speed_kmh", Double.class), r.get("recorded_at", OffsetDateTime.class).toInstant()))
                            .all().collectList()
                            .map(list -> {
                                List<PositionView> ordered = new ArrayList<>(list);
                                java.util.Collections.reverse(ordered);
                                return new MissionPositions(missionId, ordered);
                            });
                }));
    }

    // ── Incidents ────────────────────────────────────────────────────────────

    private static final String INCIDENT_SELECT = """
            SELECT i.id, i.type, i.severity, i.status, i.vehicle_id, i.vehicle_registration, i.driver_id,
                   i.incident_date_time, i.resolved_at, i.vehicle_immobilized, ic.trip_id,
                   EXISTS (SELECT 1 FROM fleet.trips t WHERE t.interruption_incident_id = i.id) AS interrupted,
                   COALESCE((SELECT min(e.created_at) FROM fleet.incident_events e WHERE e.incident_id = i.id),
                            i.incident_date_time) AS declared_at,
                   count(*) OVER () AS total
            FROM fleet.incidents i
            JOIN fleet.fleets f ON f.id = i.fleet_id
            LEFT JOIN fleet.incident_cases ic ON ic.incident_id = i.id
            WHERE f.company_id = ANY(:companies)
            """;

    public Mono<PageOf<IncidentView>> incidents(Set<UUID> companies, UUID fleetId, String severity,
                                                OffsetDateTime from, int page, int size) {
        return authorizeFleet(companies, fleetId).then(Mono.defer(() -> {
            Query q = new Query(INCIDENT_SELECT).bind("companies", array(companies));
            if (fleetId != null) q.and("i.fleet_id = :fleet", "fleet", fleetId);
            if (severity != null) q.and("i.severity = :severity", "severity", severity);
            if (from != null) q.and("i.incident_date_time >= :from", "from", local(from));
            return q.page("ORDER BY i.incident_date_time DESC, i.id", page, size, IntegrationApiService::incident);
        }));
    }

    public Mono<IncidentView> incident(Set<UUID> companies, UUID incidentId) {
        return new Query(INCIDENT_SELECT).bind("companies", array(companies)).and("i.id = :id", "id", incidentId)
                .rows(IntegrationApiService::incident).next()
                .switchIfEmpty(Mono.error(IntegrationException.notFound("Incident")));
    }

    /** Déclaration comme le ferait le bureau : mêmes règles (immobilisation, interruption, notifications). */
    public Mono<IncidentView> reportIncident(Caller caller, IncidentInput in) {
        return Mono.defer(() -> {
            Incident.Type type = enumValue(Incident.Type.class, in.type(), "type");
            Incident.Severity severity = enumValue(Incident.Severity.class, in.severity(), "severity");
            if (in.vehicleId() == null) throw IntegrationException.invalidInput("vehicleId : obligatoire.");
            if (in.description() == null || in.description().isBlank()) {
                throw IntegrationException.invalidInput("description : obligatoire.");
            }
            if (in.description().length() > 2000) throw IntegrationException.invalidInput("description : 2000 caractères au plus.");
            if ((in.latitude() == null) != (in.longitude() == null)) {
                throw IntegrationException.invalidInput("latitude et longitude vont ensemble.");
            }
            String source = in.source() == null || in.source().isBlank() ? "" : ", " + in.source().trim();
            String reportedBy = truncate(caller.name() + " (API d'intégration" + source + ")", 255);
            IncidentCaseService.CaseDetails details = in.locationLabel() == null || in.locationLabel().isBlank() ? null
                    : new IncidentCaseService.CaseDetails(truncate(in.locationLabel().trim(), 255), null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
            Mono<Void> driverCheck = in.driverId() == null ? Mono.empty()
                    : owner("SELECT f.company_id FROM fleet.drivers d LEFT JOIN fleet.fleets f ON f.id = d.fleet_id "
                    + "WHERE d.user_id = :id AND d.deleted_at IS NULL", in.driverId(), "Chauffeur", caller.companies());
            // Déclarant vide : l'incident vient d'un système, le bureau et le chauffeur sont tous prévenus.
            return owner("SELECT f.company_id FROM fleet.vehicles v LEFT JOIN fleet.fleets f ON f.id = v.fleet_id "
                    + "WHERE v.id = :id AND v.deleted_at IS NULL", in.vehicleId(), "Véhicule", caller.companies())
                    .then(driverCheck)
                    .then(Mono.defer(() -> incidents.createIncident(new ManageIncidentUseCase.CreateIncidentCommand(
                            type, in.description().trim(), severity,
                            in.occurredAt() != null ? local(in.occurredAt()) : null,
                            in.vehicleDrivable(), in.longitude(), in.latitude(), null, null, reportedBy,
                            in.vehicleId(), in.driverId(), null, details))))
                    .flatMap(saved -> incident(caller.companies(), saved.getId()));
        });
    }

    // ── Indicateurs ──────────────────────────────────────────────────────────

    public Mono<KpiView> fleetKpis(Set<UUID> companies, UUID fleetId, String period) {
        KpiSnapshot.PeriodType type = period == null ? KpiSnapshot.PeriodType.MONTHLY
                : enumValue(KpiSnapshot.PeriodType.class, period, "period");
        return owner("SELECT company_id FROM fleet.fleets WHERE id = :id AND deleted_at IS NULL", fleetId, "Flotte", companies)
                .then(Mono.defer(() -> kpis.getLatestFleetKpi(fleetId, type)))
                .switchIfEmpty(Mono.error(IntegrationException.notFound("Indicateurs de cette flotte pour cette période")))
                .map(k -> new KpiView(fleetId, k.periodType().name(), k.periodStart(), k.periodEnd(), k.totalKm(),
                        k.totalTrips(), k.availabilityRate(), k.costPerKm(), k.fuelPer100Km(), k.totalIncidents(),
                        k.incidentRate(), k.avgDriverScore(), k.calculatedAt() != null ? instant(k.calculatedAt()) : null));
    }

    // ── Outils ───────────────────────────────────────────────────────────────

    /** Requête paginée à filtres optionnels (aucune valeur nulle n'est liée). */
    private final class Query {
        private final StringBuilder sql;
        private final Map<String, Object> binds = new LinkedHashMap<>();

        Query(String base) {
            this.sql = new StringBuilder(base);
        }

        Query bind(String name, Object value) {
            binds.put(name, value);
            return this;
        }

        Query and(String condition, String name, Object value) {
            sql.append(" AND ").append(condition).append('\n');
            return bind(name, value);
        }

        <T> Flux<T> rows(Function<io.r2dbc.spi.Readable, T> mapper) {
            return spec(sql.toString()).map(mapper).all();
        }

        <T> Mono<PageOf<T>> page(String orderBy, int page, int size, Function<io.r2dbc.spi.Readable, T> mapper) {
            int p = Math.max(page, 0);
            int s = size <= 0 ? DEFAULT_SIZE : Math.min(size, MAX_SIZE);
            String paged = sql + orderBy + " LIMIT " + s + " OFFSET " + ((long) p * s);
            long[] total = {0};
            return spec(paged)
                    .map(r -> {
                        total[0] = number(r.get("total", Long.class));
                        return mapper.apply(r);
                    })
                    .all().collectList()
                    .flatMap(items -> items.isEmpty() && p > 0
                            // Page au-delà de la fin : le total vient d'une requête de comptage.
                            ? spec("SELECT count(*) AS total FROM (" + sql + ") x").map(r -> number(r.get("total", Long.class)))
                                    .one().map(n -> new PageOf<T>(p, s, n, items))
                            : Mono.just(new PageOf<>(p, s, total[0], items)));
        }

        private DatabaseClient.GenericExecuteSpec spec(String text) {
            DatabaseClient.GenericExecuteSpec spec = db.sql(text);
            for (Map.Entry<String, Object> e : binds.entrySet()) spec = spec.bind(e.getKey(), e.getValue());
            return spec;
        }
    }

    /**
     * Complète une page de missions : arrêts, références externes (toutes applications) et demande
     * d'affectation d'origine. Trois requêtes par page, quel que soit le nombre de missions.
     */
    private Mono<List<MissionView>> withDetails(List<MissionView> missions) {
        if (missions.isEmpty()) return Mono.just(missions);
        List<UUID> idList = missions.stream().map(MissionView::id).toList();
        UUID[] ids = idList.toArray(UUID[]::new);
        Mono<Map<UUID, Collection<StopView>>> stops = db.sql("""
                        SELECT id, trip_id, sequence, stop_type, location, planned_arrival, status, arrived_at,
                               completed_at, failure_reason
                        FROM fleet.trip_stops WHERE trip_id = ANY(:ids) ORDER BY trip_id, sequence
                        """)
                .bind("ids", ids)
                .map(r -> Map.entry(r.get("trip_id", UUID.class), stop(r)))
                .all().collectMultimap(Map.Entry::getKey, Map.Entry::getValue);
        // Une mission vient d'au plus une demande acceptée ; à défaut, la plus récente qui la cite.
        Mono<Map<UUID, UUID>> requests = db.sql("""
                        SELECT DISTINCT ON (trip_id) trip_id, id FROM fleet.integration_assignment_requests
                        WHERE trip_id = ANY(:ids)
                        ORDER BY trip_id, (status = 'ACCEPTED') DESC, created_at DESC
                        """)
                .bind("ids", ids)
                .map(r -> Map.entry(r.get("trip_id", UUID.class), r.get("id", UUID.class)))
                .all().collectMap(Map.Entry::getKey, Map.Entry::getValue);
        return Mono.zip(stops, references.forMissions(idList), requests)
                .map(t -> missions.stream().map(m -> new MissionView(m.id(), m.code(), m.fleetId(), m.vehicleId(),
                        m.vehiclePlate(), m.driverId(), m.status(), m.interrupted(), m.object(), m.scheduledStart(),
                        m.scheduledReturn(), m.departedAt(), m.arrivedAt(), m.completedAt(), m.distanceKm(),
                        List.copyOf(t.getT1().getOrDefault(m.id(), List.of())),
                        List.copyOf(t.getT2().getOrDefault(m.id(), List.of())),
                        t.getT3().get(m.id())))
                        .toList());
    }

    private Mono<Void> authorizeFleet(Set<UUID> companies, UUID fleetId) {
        if (fleetId == null) return Mono.empty();
        return owner("SELECT company_id FROM fleet.fleets WHERE id = :id AND deleted_at IS NULL", fleetId, "Flotte", companies);
    }

    /** Ressource existante et appartenant à une entreprise autorisée : 404 sinon, 403 si hors périmètre. */
    private Mono<Void> owner(String sql, UUID id, String what, Set<UUID> companies) {
        return db.sql(sql).bind("id", id)
                .map(r -> java.util.Optional.ofNullable(r.get("company_id", UUID.class)))
                .one()
                .switchIfEmpty(Mono.error(IntegrationException.notFound(what)))
                .flatMap(company -> company.isPresent() && companies.contains(company.get())
                        ? Mono.<Void>empty() : Mono.error(IntegrationException.outsideCompanies()));
    }

    private <T> Mono<T> denyOrMissing(String ownerSql, UUID id, String what) {
        return owner(ownerSql, id, what, Set.of()).then(Mono.error(IntegrationException.notFound(what)));
    }

    private Mono<java.util.Optional<UUID>> resourceFleet(Set<UUID> companies, String sql, UUID id, String what) {
        if (id == null) return Mono.just(java.util.Optional.empty());
        return db.sql(sql).bind("id", id)
                .map(r -> new UUID[]{r.get("fleet", UUID.class), r.get("company_id", UUID.class)})
                .one()
                .switchIfEmpty(Mono.error(IntegrationException.notFound(what)))
                .flatMap(row -> row[1] != null && companies.contains(row[1])
                        ? Mono.just(java.util.Optional.of(row[0])) : Mono.error(IntegrationException.outsideCompanies()));
    }

    private Mono<UUID> fleetManager(UUID fleetId) {
        return db.sql("SELECT manager_id FROM fleet.fleets WHERE id = :id AND deleted_at IS NULL")
                .bind("id", fleetId)
                .map(r -> java.util.Optional.ofNullable(r.get("manager_id", UUID.class)))
                .one()
                .flatMap(Mono::justOrEmpty);
    }

    private VehicleView vehicle(io.r2dbc.spi.Readable r) {
        Double lat = r.get("last_lat", Double.class);
        Double lng = r.get("last_lng", Double.class);
        OffsetDateTime at = r.get("last_position_at", OffsetDateTime.class);
        PositionView last = lat != null && lng != null && at != null
                ? new PositionView(lat, lng, r.get("last_speed", Double.class), at.toInstant()) : null;
        return new VehicleView(r.get("id", UUID.class), r.get("fleet_id", UUID.class), r.get("license_plate", String.class),
                r.get("vehicle_type", String.class), r.get("category", String.class), r.get("brand", String.class),
                r.get("model", String.class), r.get("status", String.class), r.get("current_driver_id", UUID.class), last);
    }

    private static MissionView mission(io.r2dbc.spi.Readable r) {
        LocalDateTime interruptedAt = r.get("interrupted_at", LocalDateTime.class);
        LocalDateTime resumedAt = r.get("resumed_at", LocalDateTime.class);
        boolean interrupted = interruptedAt != null && (resumedAt == null || resumedAt.isBefore(interruptedAt));
        LocalDate startDate = r.get("start_date", LocalDate.class);
        LocalTime startTime = r.get("start_time", LocalTime.class);
        return new MissionView(r.get("id", UUID.class), r.get("trip_code", String.class), r.get("fleet_id", UUID.class),
                r.get("vehicle_id", UUID.class), r.get("license_plate", String.class), r.get("driver_id", UUID.class),
                r.get("status", String.class), interrupted, r.get("mission_object", String.class),
                startDate != null && startTime != null ? offset(startDate.atTime(startTime)) : null,
                offset(r.get("scheduled_return_datetime", LocalDateTime.class)),
                instant(r.get("departure_registered_at", LocalDateTime.class)),
                instant(r.get("arrived_at", LocalDateTime.class)),
                instant(r.get("return_registered_at", LocalDateTime.class)),
                r.get("distance", BigDecimal.class), List.of(), List.of(), null);
    }

    private static StopView stop(io.r2dbc.spi.Readable r) {
        LocalDateTime planned = r.get("planned_arrival", LocalDateTime.class);
        LocalDateTime arrived = r.get("arrived_at", LocalDateTime.class);
        Integer delay = planned != null && arrived != null
                ? (int) Math.max(0, Duration.between(planned, arrived).toMinutes()) : null;
        return new StopView(r.get("id", UUID.class), number(r.get("sequence", Integer.class)).intValue(),
                r.get("stop_type", String.class), r.get("location", String.class), offset(planned),
                r.get("status", String.class), instant(arrived), instant(r.get("completed_at", LocalDateTime.class)),
                r.get("failure_reason", String.class), delay);
    }

    private static IncidentView incident(io.r2dbc.spi.Readable r) {
        String severity = r.get("severity", String.class);
        return new IncidentView(r.get("id", UUID.class), r.get("type", String.class), severity,
                r.get("status", String.class), "HIGH".equals(severity) || "CRITICAL".equals(severity),
                r.get("vehicle_id", UUID.class), r.get("vehicle_registration", String.class), r.get("driver_id", UUID.class),
                r.get("trip_id", UUID.class), Boolean.TRUE.equals(r.get("interrupted", Boolean.class)),
                Boolean.TRUE.equals(r.get("vehicle_immobilized", Boolean.class)),
                instant(r.get("incident_date_time", LocalDateTime.class)),
                instant(r.get("declared_at", LocalDateTime.class)),
                instant(r.get("resolved_at", LocalDateTime.class)));
    }

    static String displayName(String firstName, String lastName) {
        String first = firstName == null ? "" : firstName.trim();
        String last = lastName == null ? "" : lastName.trim();
        if (last.isEmpty()) return first.isEmpty() ? "Chauffeur" : first;
        String initial = last.substring(0, 1).toUpperCase() + ".";
        return first.isEmpty() ? initial : first + " " + initial;
    }

    static List<String> categories(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    static LocalDateTime local(OffsetDateTime t) {
        return t.atZoneSameInstant(ZONE).toLocalDateTime();
    }

    static OffsetDateTime offset(LocalDateTime t) {
        return t == null ? null : t.atZone(ZONE).toOffsetDateTime();
    }

    static Instant instant(LocalDateTime t) {
        return t == null ? null : t.atZone(ZONE).toInstant();
    }

    private static UUID[] array(Collection<UUID> ids) {
        return ids.toArray(UUID[]::new);
    }

    private static Long number(Number n) {
        return n == null ? 0L : n.longValue();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String value, String field) {
        if (value == null || value.isBlank()) throw IntegrationException.invalidInput(field + " : obligatoire.");
        try {
            return Enum.valueOf(type, value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw IntegrationException.invalidInput(field + " : valeur inconnue « " + value + " ».");
        }
    }
}
