package com.yowyob.fleet.application.service.integration.assignment;

import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.TripAvailabilityService;
import com.yowyob.fleet.application.service.integration.MissionReferenceStore;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentDecisionDtos.AcceptCommand;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentDecisionDtos.RefuseCommand;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentDecisionDtos.RequestAvailability;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentDecisionDtos.RequestView;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentDecisionDtos.StopView;
import com.yowyob.fleet.domain.exception.IntegrationException;
import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.model.Trip;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase.CreateTripCommand;
import com.yowyob.fleet.domain.ports.out.IntegrationEventPort;
import com.yowyob.fleet.domain.ports.out.IntegrationEventPort.AssignmentRequestDecided;
import io.r2dbc.spi.Row;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Décision du gestionnaire sur les demandes d'affectation déposées par les applications clientes
 * (« FleetMan keeps the last word »). Accepter crée la mission avec le service de création de trajet
 * existant, donc avec toutes ses règles revérifiées à ce moment ; une règle qui refuse renvoie son erreur
 * métier et la demande reste en attente. Réservé aux flottes que l'utilisateur gère ou administre.
 */
@Slf4j
@Service
public class AssignmentRequestDecisionService {

    public static final String DEFAULT_REFUSAL_CODE = "MANAGER_REFUSED";
    static final Set<String> STATUSES = Set.of("PENDING", "ACCEPTED", "REFUSED", "EXPIRED", "CANCELLED");
    static final int DEFAULT_LIMIT = 100;
    static final int MAX_LIMIT = 500;
    static final int MAX_REASON = 500;
    private static final Pattern REFUSAL_CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,29}");

    private static final String SELECT = """
            SELECT r.id, r.client_id, c.name AS client_name, c.system_name AS client_system, r.external_ref,
                   r.company_id, r.fleet_id, f.name AS fleet_name, r.slot_start, r.slot_end,
                   r.preferred_vehicle_id, pv.license_plate AS preferred_vehicle_plate, r.preferred_driver_id,
                   NULLIF(TRIM(CONCAT_WS(' ', pu.first_name, pu.last_name)), '') AS preferred_driver_name,
                   r.mission::text AS mission_json, r.mission_references::text AS references_json,
                   r.status, r.expires_at, r.trip_id, t.trip_code,
                   r.vehicle_id, v.license_plate AS vehicle_plate, r.driver_id,
                   NULLIF(TRIM(CONCAT_WS(' ', du.first_name, du.last_name)), '') AS driver_name,
                   r.refusal_code, r.refusal_reason, r.decided_by, r.decided_at, r.cancel_reason, r.cancelled_at,
                   r.correlation_id, r.created_at
            FROM fleet.integration_assignment_requests r
            JOIN fleet.integration_clients c ON c.id = r.client_id
            JOIN fleet.fleets f ON f.id = r.fleet_id
            LEFT JOIN fleet.vehicles pv ON pv.id = r.preferred_vehicle_id
            LEFT JOIN fleet.users pu ON pu.id = r.preferred_driver_id
            LEFT JOIN fleet.vehicles v ON v.id = r.vehicle_id
            LEFT JOIN fleet.users du ON du.id = r.driver_id
            LEFT JOIN fleet.trips t ON t.id = r.trip_id
            """;

    /** Demande lue en base : la vue du gestionnaire et ce qu'il faut pour décider. */
    record Loaded(RequestView view, UUID companyId, String missionJson, String referencesJson) {}

    private final DatabaseClient db;
    private final AccessScopeService accessScope;
    private final TripAvailabilityService availability;
    private final ManageTripUseCase trips;
    private final MissionReferenceStore references;
    private final IntegrationEventPort events;
    private final ObjectMapper json;
    private final TransactionalOperator tx;
    private final Clock clock;

    @Autowired
    public AssignmentRequestDecisionService(DatabaseClient db, AccessScopeService accessScope,
                                            TripAvailabilityService availability, ManageTripUseCase trips,
                                            MissionReferenceStore references, IntegrationEventPort events,
                                            ObjectMapper json, ReactiveTransactionManager transactionManager) {
        this(db, accessScope, availability, trips, references, events, json,
                TransactionalOperator.create(transactionManager), Clock.system(AssignmentDecisionMission.ZONE));
    }

    AssignmentRequestDecisionService(DatabaseClient db, AccessScopeService accessScope,
                                     TripAvailabilityService availability, ManageTripUseCase trips,
                                     MissionReferenceStore references, IntegrationEventPort events,
                                     ObjectMapper json, TransactionalOperator tx, Clock clock) {
        this.db = db;
        this.accessScope = accessScope;
        this.availability = availability;
        this.trips = trips;
        this.references = references;
        this.events = events;
        this.json = json;
        this.tx = tx;
        this.clock = clock;
    }

    /** Heure du Cameroun (comme les créneaux et l'échéance des demandes). */
    private LocalDateTime now() {
        return LocalDateTime.now(clock.withZone(AssignmentDecisionMission.ZONE));
    }

    // ── Lecture ──────────────────────────────────────────────────────────────

    /** Demandes des flottes gérées ou administrées par l'utilisateur, les plus récentes d'abord. */
    public Flux<RequestView> list(UUID actorId, String status, UUID fleetId, Integer limit) {
        String st = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
        if (st != null && !STATUSES.contains(st)) return Flux.error(AssignmentDecisionErrors.invalidStatus(status));
        int size = limit == null || limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        return accessScope.resolveLocalUserId(actorId).flatMapMany(actor -> {
            Mono<Void> fleetCheck = fleetId == null ? Mono.empty() : assertScope(actor, fleetId);
            String where = "WHERE (f.manager_id = :actor OR f.company_id = :actor) AND f.deleted_at IS NULL"
                    + (st != null ? " AND r.status = :status" : "")
                    + (fleetId != null ? " AND r.fleet_id = :fleet" : "")
                    + " ORDER BY r.created_at DESC, r.id LIMIT :limit";
            DatabaseClient.GenericExecuteSpec spec = db.sql(SELECT + where).bind("actor", actor).bind("limit", size);
            if (st != null) spec = spec.bind("status", st);
            if (fleetId != null) spec = spec.bind("fleet", fleetId);
            DatabaseClient.GenericExecuteSpec query = spec;
            return fleetCheck.thenMany(Flux.defer(() -> query.map(this::toLoaded).all()))
                    .map(Loaded::view);
        });
    }

    public Mono<RequestView> get(UUID actorId, UUID requestId) {
        return accessScope.resolveLocalUserId(actorId)
                .flatMap(actor -> loadInScope(actor, requestId))
                .map(Loaded::view);
    }

    /** Véhicules et chauffeurs libres sur le créneau de la demande (mêmes règles que le planning des trajets). */
    public Mono<RequestAvailability> availability(UUID actorId, UUID requestId, UUID vehicleId, UUID driverId) {
        return accessScope.resolveLocalUserId(actorId)
                .flatMap(actor -> loadInScope(actor, requestId))
                .flatMap(loaded -> {
                    RequestView r = loaded.view();
                    return availability.find(actorId, new TripAvailabilityService.Query(r.slotStart(), r.slotEnd(),
                                    r.fleetId(), vehicleId, driverId, null))
                            .map(a -> new RequestAvailability(r.id(), r.fleetId(), r.slotStart(), r.slotEnd(),
                                    r.preferredVehicleId(),
                                    r.preferredVehicleId() != null
                                            && a.vehicles().stream().anyMatch(v -> r.preferredVehicleId().equals(v.id())),
                                    r.preferredDriverId(),
                                    r.preferredDriverId() != null
                                            && a.drivers().stream().anyMatch(d -> r.preferredDriverId().equals(d.id())),
                                    a.vehicles(), a.drivers(), a.unavailableVehicles(), a.unavailableDrivers()));
                });
    }

    // ── Décision ─────────────────────────────────────────────────────────────

    /**
     * Accepte la demande : réserve la décision (mise à jour conditionnelle sur PENDING, ce qui écarte une
     * seconde acceptation simultanée), crée le trajet avec le service existant, lie le trajet à la demande et
     * pose les références externes, le tout dans une seule transaction : si une règle refuse, rien n'est
     * gardé et la demande reste PENDING. L'événement n'est publié qu'après la validation.
     */
    public Mono<RequestView> accept(UUID actorId, UUID requestId, AcceptCommand cmd) {
        return accessScope.resolveLocalUserId(actorId).flatMap(actor -> loadInScope(actor, requestId).flatMap(loaded -> {
            RequestView r = loaded.view();
            IntegrationException blocked = blocker(r);
            if (blocked != null) return Mono.error(blocked);
            UUID vehicleId = cmd != null && cmd.vehicleId() != null ? cmd.vehicleId() : r.preferredVehicleId();
            UUID driverId = cmd != null && cmd.driverId() != null ? cmd.driverId() : r.preferredDriverId();
            if (vehicleId == null || driverId == null) return Mono.error(AssignmentDecisionErrors.crewRequired());
            AssignmentDecisionMission.Parsed mission;
            try {
                mission = AssignmentDecisionMission.parse(json, loaded.missionJson(), loaded.referencesJson());
            } catch (RuntimeException e) {
                return Mono.error(e);
            }
            CreateTripCommand create = new CreateTripCommand(vehicleId, driverId, r.fleetId(), actorId,
                    r.slotStart().toLocalDate(), r.slotStart().toLocalTime(), mission.departureLocation(),
                    mission.departureLatitude(), mission.departureLongitude(), null, null, mission.object(),
                    null, null, null, r.slotEnd(), List.of(), mission.stopInputs());

            Mono<Trip> work = claim(r.id(), actor, vehicleId, driverId)
                    .then(Mono.defer(() -> trips.createTrip(create)))
                    // Jamais de demande ACCEPTED sans mission : un résultat vide annule la transaction.
                    .switchIfEmpty(Mono.error(() -> new IllegalStateException("Trajet non créé pour la demande " + r.id())))
                    .flatMap(trip -> linkTrip(r.id(), trip.getId())
                            .then(attachReferences(trip.getId(), r.clientId(), mission))
                            .thenReturn(trip));
            return tx.transactional(work)
                    .flatMap(trip -> publish(new AssignmentRequestDecided(r.id(), r.externalRef(), "ACCEPTED",
                            trip.getId(), vehicleId, driverId, null, null, loaded.companyId(), r.correlationId())))
                    .then(Mono.defer(() -> load(requestId)))
                    .map(Loaded::view);
        }));
    }

    /** Refuse la demande avec un motif (obligatoire) et un code (MANAGER_REFUSED par défaut). */
    public Mono<RequestView> refuse(UUID actorId, UUID requestId, RefuseCommand cmd) {
        String reason = cmd == null || cmd.reason() == null ? "" : cmd.reason().trim();
        if (reason.isEmpty() || reason.length() > MAX_REASON) return Mono.error(AssignmentDecisionErrors.reasonRequired());
        String code = cmd.code() == null || cmd.code().isBlank() ? DEFAULT_REFUSAL_CODE
                : cmd.code().trim().toUpperCase(Locale.ROOT);
        if (!REFUSAL_CODE.matcher(code).matches()) return Mono.error(AssignmentDecisionErrors.invalidRefusalCode());
        return accessScope.resolveLocalUserId(actorId).flatMap(actor -> loadInScope(actor, requestId).flatMap(loaded -> {
            RequestView r = loaded.view();
            IntegrationException blocked = blocker(r);
            if (blocked != null) return Mono.error(blocked);
            LocalDateTime now = now();
            return db.sql("""
                            UPDATE fleet.integration_assignment_requests
                            SET status = 'REFUSED', refusal_code = :code, refusal_reason = :reason,
                                decided_by = :by, decided_at = :now, updated_at = :now
                            WHERE id = :id AND status = 'PENDING' AND expires_at > :now
                            """)
                    .bind("code", code).bind("reason", reason).bind("by", actor).bind("now", now).bind("id", r.id())
                    .fetch().rowsUpdated()
                    .flatMap(n -> n > 0 ? Mono.<Void>empty() : conflict(r.id()))
                    .then(Mono.defer(() -> publish(new AssignmentRequestDecided(r.id(), r.externalRef(), "REFUSED",
                            null, null, null, code, reason, loaded.companyId(), r.correlationId()))))
                    .then(Mono.defer(() -> load(requestId)))
                    .map(Loaded::view);
        }));
    }

    // ── Étapes ───────────────────────────────────────────────────────────────

    /** null si la demande peut être décidée, sinon l'erreur 409 à renvoyer. */
    static IntegrationException blocker(RequestView r) {
        if (!"PENDING".equals(r.status())) return AssignmentDecisionErrors.notPending(r.status());
        if (r.expired()) return AssignmentDecisionErrors.expired();
        return null;
    }

    /** Prend la décision pour soi : une seule acceptation passe, l'autre trouve la demande déjà décidée. */
    private Mono<Void> claim(UUID requestId, UUID actor, UUID vehicleId, UUID driverId) {
        LocalDateTime now = now();
        return db.sql("""
                        UPDATE fleet.integration_assignment_requests
                        SET status = 'ACCEPTED', vehicle_id = :vehicle, driver_id = :driver,
                            decided_by = :by, decided_at = :now, updated_at = :now
                        WHERE id = :id AND status = 'PENDING' AND expires_at > :now
                        """)
                .bind("vehicle", vehicleId).bind("driver", driverId).bind("by", actor).bind("now", now)
                .bind("id", requestId)
                .fetch().rowsUpdated()
                .flatMap(n -> n > 0 ? Mono.<Void>empty() : conflict(requestId));
    }

    /** La mise à jour conditionnelle n'a rien changé : la demande a été décidée, annulée ou a expiré entre-temps. */
    private Mono<Void> conflict(UUID requestId) {
        return db.sql("SELECT status, expires_at FROM fleet.integration_assignment_requests WHERE id = :id")
                .bind("id", requestId)
                .map((row, meta) -> new Object[]{row.get("status", String.class), row.get("expires_at", LocalDateTime.class)})
                .one()
                .switchIfEmpty(Mono.error(AssignmentDecisionErrors.notFound()))
                .flatMap(a -> Mono.error("PENDING".equals(a[0])
                        ? AssignmentDecisionErrors.expired()
                        : AssignmentDecisionErrors.notPending((String) a[0])));
    }

    private Mono<Void> linkTrip(UUID requestId, UUID tripId) {
        return db.sql("UPDATE fleet.integration_assignment_requests SET trip_id = :trip WHERE id = :id")
                .bind("trip", tripId).bind("id", requestId)
                .fetch().rowsUpdated().then();
    }

    /** Références de la mission, puis celles de chaque arrêt sur l'arrêt créé de même rang. */
    private Mono<Void> attachReferences(UUID tripId, UUID clientId, AssignmentDecisionMission.Parsed mission) {
        Mono<Void> missionRefs = references.add(tripId, null, clientId, mission.references());
        boolean stopRefs = mission.stops().stream().anyMatch(s -> !s.references().isEmpty());
        if (!stopRefs) return missionRefs;
        return missionRefs.then(db.sql("SELECT id FROM fleet.trip_stops WHERE trip_id = :trip ORDER BY sequence")
                        .bind("trip", tripId)
                        .map((row, meta) -> row.get("id", UUID.class))
                        .all().collectList())
                .flatMapMany(stopIds -> {
                    List<Mono<Void>> adds = new ArrayList<>();
                    for (int i = 0; i < mission.stops().size() && i < stopIds.size(); i++) {
                        List<ExternalReference> refs = mission.stops().get(i).references();
                        if (!refs.isEmpty()) adds.add(references.add(tripId, stopIds.get(i), clientId, refs));
                    }
                    return Flux.concat(adds);
                })
                .then();
    }

    /** Publication « au mieux » : un échec n'annule pas une décision déjà enregistrée. */
    private Mono<Void> publish(AssignmentRequestDecided event) {
        return Mono.defer(() -> events.assignmentRequestDecided(event))
                .onErrorResume(e -> {
                    log.warn("Publication de fleet.assignment-request.decided impossible pour {} : {}",
                            event.requestId(), e.getMessage());
                    return Mono.empty();
                });
    }

    // ── Lecture en base ──────────────────────────────────────────────────────

    private Mono<Loaded> load(UUID requestId) {
        return db.sql(SELECT + "WHERE r.id = :id").bind("id", requestId)
                .map(this::toLoaded)
                .one()
                .switchIfEmpty(Mono.error(AssignmentDecisionErrors.notFound()));
    }

    private Mono<Loaded> loadInScope(UUID actor, UUID requestId) {
        return load(requestId).flatMap(l -> assertScope(actor, l.view().fleetId()).thenReturn(l));
    }

    private Mono<Void> assertScope(UUID actor, UUID fleetId) {
        return accessScope.assertFleetAccess(actor, fleetId)
                .onErrorMap(e -> !(e instanceof IntegrationException),
                        e -> AssignmentDecisionErrors.outsideScope());
    }

    private Loaded toLoaded(Row row, io.r2dbc.spi.RowMetadata meta) {
        String missionJson = row.get("mission_json", String.class);
        String referencesJson = row.get("references_json", String.class);
        AssignmentDecisionMission.Parsed mission = null;
        try {
            mission = AssignmentDecisionMission.parse(json, missionJson, referencesJson);
        } catch (RuntimeException e) {
            log.warn("Demande d'affectation {} : mission illisible ({})", row.get("id", UUID.class), e.getMessage());
        }
        List<StopView> stops = new ArrayList<>();
        if (mission != null) {
            for (int i = 0; i < mission.stops().size(); i++) {
                var s = mission.stops().get(i);
                var in = s.input();
                stops.add(new StopView(i + 1, in.stopType(), in.location(), in.latitude(), in.longitude(),
                        in.plannedArrival(), in.contactName(), in.contactPhone(), in.instructions(), s.references()));
            }
        }
        String status = row.get("status", String.class);
        LocalDateTime expiresAt = row.get("expires_at", LocalDateTime.class);
        boolean expired = "PENDING".equals(status) && expiresAt != null && !expiresAt.isAfter(now());
        RequestView view = new RequestView(row.get("id", UUID.class), row.get("client_id", UUID.class),
                row.get("client_name", String.class), row.get("client_system", String.class),
                row.get("external_ref", String.class), row.get("fleet_id", UUID.class), row.get("fleet_name", String.class),
                row.get("slot_start", LocalDateTime.class), row.get("slot_end", LocalDateTime.class),
                mission != null ? mission.object() : null, mission != null ? mission.departureLocation() : null,
                List.copyOf(stops), mission != null ? mission.references() : List.of(),
                row.get("preferred_vehicle_id", UUID.class), row.get("preferred_vehicle_plate", String.class),
                row.get("preferred_driver_id", UUID.class), row.get("preferred_driver_name", String.class),
                status, expiresAt, expired,
                row.get("trip_id", UUID.class), row.get("trip_code", String.class),
                row.get("vehicle_id", UUID.class), row.get("vehicle_plate", String.class),
                row.get("driver_id", UUID.class), row.get("driver_name", String.class),
                row.get("refusal_code", String.class), row.get("refusal_reason", String.class),
                row.get("decided_by", UUID.class), row.get("decided_at", LocalDateTime.class),
                row.get("cancel_reason", String.class), row.get("cancelled_at", LocalDateTime.class),
                row.get("correlation_id", String.class), row.get("created_at", LocalDateTime.class));
        return new Loaded(view, row.get("company_id", UUID.class), missionJson, referencesJson);
    }
}
