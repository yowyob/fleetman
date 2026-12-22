package com.yowyob.fleet.application.service.integration.assignment;

import com.yowyob.fleet.application.service.AppNotifier;
import com.yowyob.fleet.application.service.TripAvailabilityService;
import com.yowyob.fleet.application.service.integration.IntegrationApiService;
import com.yowyob.fleet.domain.exception.IntegrationException;
import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase;
import com.yowyob.fleet.domain.ports.out.IntegrationEventPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.Parameter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Demandes d'affectation, côté application cliente : création (createAssignmentRequest), lecture
 * (getAssignmentRequest), annulation (cancelAssignmentRequest) et expiration des demandes non décidées.
 * La décision du gestionnaire (accepter, refuser) est traitée à part.
 *
 * <p>Table fleet.integration_assignment_requests (077). Créneau, échéance et horodatages sont enregistrés
 * en heure du Cameroun (comme fleet.trips) ; la réponse donne les instants en UTC.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssignmentRequestClientService {

    static final int REASON_MAX = 500;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("HH:mm");

    private final DatabaseClient db;
    private final TripAvailabilityService availability;
    private final ManageTripUseCase trips;
    private final AppNotifier notifier;
    private final IntegrationEventPort events;
    private final ObjectMapper json = JsonMapper.builderWithJackson2Defaults().build();
    /** Horloge au fuseau du Cameroun (remplaçable dans les tests). */
    Clock clock = Clock.system(IntegrationApiService.ZONE);

    // ── Forme du contrat (AssignmentRequestInput, StopInput, AssignmentRequest) ──

    public record StopInput(String type, String location, Double latitude, Double longitude, OffsetDateTime plannedArrival,
                            String contactName, String contactPhone, String instructions, List<ExternalReference> references) {}

    public record MissionInput(String object, String departureLocation, List<StopInput> stops) {}

    public record AssignmentRequestInput(String externalRef, UUID fleetId, OffsetDateTime from, OffsetDateTime to,
                                         UUID vehicleId, UUID driverId, MissionInput mission,
                                         List<ExternalReference> references, OffsetDateTime expiresAt) {}

    public record CancelInput(String reason) {}

    public record Refusal(String code, String reason) {}

    public record AssignmentRequestView(UUID id, String externalRef, String status, Instant createdAt, Instant decidedAt,
                                        UUID missionId, UUID vehicleId, UUID driverId, Refusal refusal) {}

    /** Application appelante : identifiant interne (integration_clients.id), nom affiché, entreprises autorisées. */
    public record Client(UUID id, String name, Set<UUID> companies) {}

    /** Ligne de la table utile aux lectures et à l'annulation. */
    record Row(UUID id, UUID clientId, String externalRef, UUID companyId, UUID fleetId, LocalDateTime slotStart,
               LocalDateTime slotEnd, UUID preferredVehicleId, UUID preferredDriverId, String status, UUID vehicleId,
               UUID driverId, UUID tripId, String refusalCode, String refusalReason, LocalDateTime decidedAt,
               LocalDateTime createdAt, String object) {}

    private record Fleet(UUID id, String name, UUID companyId, UUID managerId) {
        /** Acteur des contrôles du planning : le gestionnaire de la flotte, à défaut le compte entreprise. */
        UUID actor() {
            return managerId != null ? managerId : companyId;
        }
    }

    // ── Création ─────────────────────────────────────────────────────────────

    public Mono<AssignmentRequestView> create(Client client, AssignmentRequestInput input, String correlationId) {
        return Mono.defer(() -> {
            LocalDateTime now = now();
            AssignmentRequestValidator.Validated v = AssignmentRequestValidator.validate(input, now);
            return fleet(v.fleetId())
                    .flatMap(f -> client.companies().contains(f.companyId())
                            ? Mono.just(f) : Mono.<Fleet>error(IntegrationException.outsideCompanies()))
                    .flatMap(f -> existingByRef(client.id(), v.externalRef())
                            .flatMap(id -> Mono.<Fleet>error(AssignmentRequestErrors.duplicateExternalRef(v.externalRef(), id)))
                            .defaultIfEmpty(f))
                    .flatMap(f -> checkPreferredResources(f, v).thenReturn(f))
                    .flatMap(f -> insert(client, f, v, correlationId, now)
                            .flatMap(view -> notifyCreated(client, f, v, view.id()).thenReturn(view)));
        });
    }

    private Mono<Fleet> fleet(UUID fleetId) {
        return db.sql("SELECT id, name, company_id, manager_id FROM fleet.fleets WHERE id = :id AND deleted_at IS NULL")
                .bind("id", fleetId)
                .map((r, m) -> new Fleet(r.get("id", UUID.class), r.get("name", String.class), r.get("company_id", UUID.class),
                        r.get("manager_id", UUID.class)))
                .one()
                .switchIfEmpty(Mono.error(IntegrationException.notFound("Flotte")));
    }

    private Mono<UUID> existingByRef(UUID clientId, String externalRef) {
        return db.sql("SELECT id FROM fleet.integration_assignment_requests WHERE client_id = :client AND external_ref = :ref")
                .bind("client", clientId).bind("ref", externalRef)
                .map((r, m) -> r.get("id", UUID.class))
                .one();
    }

    /** Véhicule et chauffeur préférés : de la flotte demandée (422), puis libres sur le créneau (409). */
    private Mono<Void> checkPreferredResources(Fleet fleet, AssignmentRequestValidator.Validated v) {
        if (v.vehicleId() == null && v.driverId() == null) return Mono.empty();
        Mono<Void> vehicleInFleet = v.vehicleId() == null ? Mono.empty()
                : resourceFleet("SELECT fleet_id FROM fleet.vehicles WHERE id = :id AND deleted_at IS NULL", v.vehicleId())
                        .filter(fleet.id()::equals)
                        .switchIfEmpty(Mono.error(AssignmentRequestErrors.vehicleNotInFleet()))
                        .then();
        Mono<Void> driverInFleet = v.driverId() == null ? Mono.empty()
                : resourceFleet("SELECT fleet_id FROM fleet.drivers WHERE user_id = :id AND deleted_at IS NULL", v.driverId())
                        .filter(fleet.id()::equals)
                        .switchIfEmpty(Mono.error(AssignmentRequestErrors.driverNotInFleet()))
                        .then();
        return vehicleInFleet.then(driverInFleet)
                .then(Mono.defer(() -> availability.find(fleet.actor(), new TripAvailabilityService.Query(
                        v.slotStart(), v.slotEnd(), fleet.id(), v.vehicleId(), v.driverId(), null))))
                .flatMap(a -> {
                    if (v.vehicleId() != null && a.vehicles().stream().noneMatch(o -> v.vehicleId().equals(o.id()))) {
                        return Mono.error(AssignmentRequestErrors.vehicleUnavailable());
                    }
                    if (v.driverId() != null && a.drivers().stream().noneMatch(o -> v.driverId().equals(o.id()))) {
                        return Mono.error(AssignmentRequestErrors.driverUnavailable());
                    }
                    return Mono.<Void>empty();
                });
    }

    private Mono<UUID> resourceFleet(String sql, UUID id) {
        return db.sql(sql).bind("id", id)
                .map((r, m) -> Optional.ofNullable(r.get("fleet_id", UUID.class)))
                .one()
                .flatMap(Mono::justOrEmpty);
    }

    private Mono<AssignmentRequestView> insert(Client client, Fleet fleet, AssignmentRequestValidator.Validated v,
                                               String correlationId, LocalDateTime now) {
        UUID id = UUID.randomUUID();
        return db.sql("""
                        INSERT INTO fleet.integration_assignment_requests
                            (id, client_id, external_ref, company_id, fleet_id, slot_start, slot_end, preferred_vehicle_id,
                             preferred_driver_id, mission, mission_references, status, expires_at, correlation_id,
                             created_at, updated_at)
                        VALUES (:id, :client, :ref, :company, :fleet, :start, :end, :vehicle, :driver,
                                CAST(:mission AS jsonb), CAST(:refs AS jsonb), 'PENDING', :expires, :correlation, :now, :now)
                        """)
                .bind("id", id).bind("client", client.id()).bind("ref", v.externalRef())
                .bind("company", fleet.companyId()).bind("fleet", fleet.id()).bind("start", v.slotStart()).bind("end", v.slotEnd())
                .bind("vehicle", Parameter.fromOrEmpty(v.vehicleId(), UUID.class))
                .bind("driver", Parameter.fromOrEmpty(v.driverId(), UUID.class))
                .bind("mission", json.writeValueAsString(v.mission()))
                .bind("refs", json.writeValueAsString(AssignmentRequestValidator.refsJson(v.missionReferences())))
                .bind("expires", v.expiresAt())
                .bind("correlation", Parameter.fromOrEmpty(correlationId, String.class))
                .bind("now", now)
                .fetch().rowsUpdated()
                .thenReturn(new AssignmentRequestView(id, v.externalRef(), "PENDING", instant(now), null, null,
                        v.vehicleId(), v.driverId(), null))
                // Deux envois simultanés de la même référence : l'index unique tranche, on répond comme au contrôle.
                .onErrorResume(DataIntegrityViolationException.class, e -> existingByRef(client.id(), v.externalRef())
                        .flatMap(existing -> Mono.<AssignmentRequestView>error(
                                AssignmentRequestErrors.duplicateExternalRef(v.externalRef(), existing)))
                        .switchIfEmpty(Mono.error(e)));
    }

    private Mono<Void> notifyCreated(Client client, Fleet fleet, AssignmentRequestValidator.Validated v, UUID requestId) {
        String message = client.name() + " demande une mission " + slot(v.slotStart(), v.slotEnd())
                + " (" + fleet.name() + ") : " + v.object() + ".";
        return notifier.toFleetManager(fleet.id(), null, "Nouvelle demande d'affectation", message, AppNotifier.Level.INFO,
                "ASSIGNMENT_REQUEST_RECEIVED", AppNotifier.refs("assignmentRequestId", requestId, "fleetId", fleet.id()));
    }

    // ── Lecture ──────────────────────────────────────────────────────────────

    public Mono<AssignmentRequestView> get(Client client, UUID requestId) {
        return load(client, requestId).map(AssignmentRequestClientService::view);
    }

    /** Demande visible seulement par l'application qui l'a créée (404 sinon), et dans une entreprise autorisée (403). */
    Mono<Row> load(Client client, UUID requestId) {
        return db.sql("""
                        SELECT id, client_id, external_ref, company_id, fleet_id, slot_start, slot_end, preferred_vehicle_id,
                               preferred_driver_id, status, vehicle_id, driver_id, trip_id, refusal_code, refusal_reason,
                               decided_at, created_at, mission->>'object' AS object
                        FROM fleet.integration_assignment_requests WHERE id = :id AND client_id = :client
                        """)
                .bind("id", requestId).bind("client", client.id())
                .map((r, m) -> new Row(r.get("id", UUID.class), r.get("client_id", UUID.class), r.get("external_ref", String.class),
                        r.get("company_id", UUID.class), r.get("fleet_id", UUID.class), r.get("slot_start", LocalDateTime.class),
                        r.get("slot_end", LocalDateTime.class), r.get("preferred_vehicle_id", UUID.class),
                        r.get("preferred_driver_id", UUID.class), r.get("status", String.class), r.get("vehicle_id", UUID.class),
                        r.get("driver_id", UUID.class), r.get("trip_id", UUID.class), r.get("refusal_code", String.class),
                        r.get("refusal_reason", String.class), r.get("decided_at", LocalDateTime.class),
                        r.get("created_at", LocalDateTime.class), r.get("object", String.class)))
                .one()
                .switchIfEmpty(Mono.error(IntegrationException.notFound("Demande d'affectation")))
                .flatMap(row -> client.companies().contains(row.companyId())
                        ? Mono.just(row) : Mono.error(IntegrationException.outsideCompanies()));
    }

    /** Ressources retenues ; tant que la demande attend, celles que le client a proposées. */
    static AssignmentRequestView view(Row r) {
        boolean pending = "PENDING".equals(r.status());
        UUID vehicle = r.vehicleId() != null ? r.vehicleId() : pending ? r.preferredVehicleId() : null;
        UUID driver = r.driverId() != null ? r.driverId() : pending ? r.preferredDriverId() : null;
        Refusal refusal = "REFUSED".equals(r.status()) ? new Refusal(r.refusalCode(), r.refusalReason()) : null;
        return new AssignmentRequestView(r.id(), r.externalRef(), r.status(), instant(r.createdAt()), instant(r.decidedAt()),
                r.tripId(), vehicle, driver, refusal);
    }

    // ── Annulation ───────────────────────────────────────────────────────────

    /**
     * PENDING : annulée directement. ACCEPTED : la mission, si elle n'est pas partie, est annulée par le
     * service du planning (au nom du gestionnaire de la flotte, motif préfixé du nom de l'application).
     * Sinon 409.
     */
    @Transactional
    public Mono<AssignmentRequestView> cancel(Client client, UUID requestId, CancelInput input) {
        return Mono.defer(() -> {
            String reason = input == null || input.reason() == null ? null : input.reason().trim();
            if (reason == null || reason.isEmpty()) {
                return Mono.error(AssignmentRequestErrors.invalid(Map.of("reason", "obligatoire")));
            }
            if (reason.length() > REASON_MAX) {
                return Mono.error(AssignmentRequestErrors.invalid(Map.of("reason", "au plus " + REASON_MAX + " caractères")));
            }
            return cancel(client, requestId, reason, 0);
        });
    }

    private Mono<AssignmentRequestView> cancel(Client client, UUID requestId, String reason, int attempt) {
        return load(client, requestId).flatMap(row -> switch (row.status()) {
            case "PENDING" -> markCancelled(row, "PENDING", reason)
                    .flatMap(done -> done ? finishCancel(client, row, reason, false) : retry(client, requestId, reason, attempt));
            case "ACCEPTED" -> tripStatus(row.tripId()).flatMap(status -> cancelAccepted(client, row, reason, status, attempt));
            default -> Mono.<AssignmentRequestView>error(AssignmentRequestErrors.notCancellable(row.status()));
        });
    }

    private Mono<AssignmentRequestView> cancelAccepted(Client client, Row row, String reason, String tripStatus, int attempt) {
        // Mission supprimée ou déjà annulée côté FleetMan : rien à défaire, la demande est close.
        if (tripStatus.isEmpty() || "CANCELLED".equals(tripStatus)) {
            return markCancelled(row, "ACCEPTED", reason)
                    .flatMap(done -> done ? finishCancel(client, row, reason, false) : retry(client, row.id(), reason, attempt));
        }
        if (!"SCHEDULED".equals(tripStatus)) {
            return Mono.error(AssignmentRequestErrors.missionAlreadyStarted(tripStatus));
        }
        return fleet(row.fleetId())
                .flatMap(f -> trips.cancelTrip(row.tripId(), tripReason(client.name(), reason), f.actor()))
                .then(markCancelled(row, "ACCEPTED", reason))
                .flatMap(done -> done ? finishCancel(client, row, reason, true) : retry(client, row.id(), reason, attempt));
    }

    /** La demande a changé d'état entre la lecture et l'écriture (décision, expiration) : on relit une fois. */
    private Mono<AssignmentRequestView> retry(Client client, UUID requestId, String reason, int attempt) {
        if (attempt >= 1) {
            return load(client, requestId).flatMap(r -> Mono.error(AssignmentRequestErrors.notCancellable(r.status())));
        }
        return cancel(client, requestId, reason, attempt + 1);
    }

    private Mono<String> tripStatus(UUID tripId) {
        if (tripId == null) return Mono.just("");
        return db.sql("SELECT status FROM fleet.trips WHERE id = :id AND deleted_at IS NULL")
                .bind("id", tripId)
                .map((r, m) -> r.get("status", String.class))
                .one()
                .defaultIfEmpty("");
    }

    private Mono<Boolean> markCancelled(Row row, String expectedStatus, String reason) {
        LocalDateTime now = now();
        return db.sql("""
                        UPDATE fleet.integration_assignment_requests
                        SET status = 'CANCELLED', cancel_reason = :reason, cancelled_at = :now, updated_at = :now
                        WHERE id = :id AND status = :expected
                        """)
                .bind("reason", reason).bind("now", now).bind("id", row.id()).bind("expected", expectedStatus)
                .fetch().rowsUpdated()
                .map(n -> n > 0);
    }

    private Mono<AssignmentRequestView> finishCancel(Client client, Row row, String reason, boolean missionCancelled) {
        String message = client.name() + " a annulé sa demande " + row.externalRef()
                + (row.slotStart() != null ? " " + slot(row.slotStart(), row.slotEnd()) : "")
                + (row.object() != null ? " (" + row.object() + ")" : "")
                + (missionCancelled ? ", la mission prévue est annulée" : "")
                + ". Motif : " + reason;
        return notifier.toFleetManager(row.fleetId(), null, "Demande d'affectation annulée", message,
                        AppNotifier.Level.WARNING, "ASSIGNMENT_REQUEST_CANCELLED",
                        AppNotifier.refs("assignmentRequestId", row.id(), "tripId", row.tripId(), "fleetId", row.fleetId()))
                .then(load(client, row.id()))
                .map(AssignmentRequestClientService::view);
    }

    static String tripReason(String clientName, String reason) {
        String full = "Annulé par " + clientName + " : " + reason;
        return full.length() <= REASON_MAX ? full : full.substring(0, REASON_MAX);
    }

    // ── Expiration ───────────────────────────────────────────────────────────

    /**
     * Passe en EXPIRED les demandes PENDING dont l'échéance est dépassée et publie la décision EXPIRED.
     * Sûr avec plusieurs instances : l'UPDATE conditionnel ne rend chaque demande qu'à une seule d'entre elles.
     */
    public Mono<Long> expireDue() {
        LocalDateTime now = now();
        return db.sql("""
                        UPDATE fleet.integration_assignment_requests
                        SET status = 'EXPIRED', decided_at = :now, updated_at = :now
                        WHERE status = 'PENDING' AND expires_at <= :now
                        RETURNING id, external_ref, company_id, correlation_id
                        """)
                .bind("now", now)
                .map((r, m) -> new IntegrationEventPort.AssignmentRequestDecided(r.get("id", UUID.class),
                        r.get("external_ref", String.class), "EXPIRED", null, null, null, null, null,
                        r.get("company_id", UUID.class), r.get("correlation_id", String.class)))
                .all()
                .concatMap(event -> events.assignmentRequestDecided(event)
                        .onErrorResume(e -> {
                            log.warn("Décision EXPIRED non publiée pour la demande {} : {}", event.requestId(), e.getMessage());
                            return Mono.empty();
                        })
                        .thenReturn(event))
                .count();
    }

    // ── Utilitaires ──────────────────────────────────────────────────────────

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    static Instant instant(LocalDateTime t) {
        return t == null ? null : t.atZone(IntegrationApiService.ZONE).toInstant();
    }

    /** « le 25/11/2026 de 08:00 à 12:00 », ou « du 25/11/2026 22:00 au 26/11/2026 06:00 ». */
    static String slot(LocalDateTime start, LocalDateTime end) {
        if (end == null || start.toLocalDate().equals(end.toLocalDate())) {
            return "le " + start.format(DAY) + " de " + start.format(HOUR) + (end != null ? " à " + end.format(HOUR) : "");
        }
        return "du " + start.format(DAY) + " " + start.format(HOUR) + " au " + end.format(DAY) + " " + end.format(HOUR);
    }
}
