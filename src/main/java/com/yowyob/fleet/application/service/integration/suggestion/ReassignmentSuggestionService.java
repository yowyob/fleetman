package com.yowyob.fleet.application.service.integration.suggestion;

import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.AppNotifier;
import com.yowyob.fleet.application.service.integration.IntegrationApiService;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionStore.Detailed;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionStore.Owner;
import com.yowyob.fleet.application.service.integration.suggestion.ReassignmentSuggestionStore.Suggestion;
import com.yowyob.fleet.application.service.integration.suggestion.SuggestionRules.Check;
import com.yowyob.fleet.application.service.integration.suggestion.SuggestionRules.Mission;
import com.yowyob.fleet.domain.exception.FleetException;
import com.yowyob.fleet.domain.exception.IntegrationException;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Suggestions de réaffectation venues d'une application cliente (optimisation, planification) :
 * vérifiées dès réception par les règles FleetMan ({@link SuggestionRules}), puis appliquées ou
 * écartées par le gestionnaire de la flotte. Rien ne change sur la mission sans cette décision.
 *
 * <p>Expiration : évaluation paresseuse. Avant chaque lecture ou décision, une mise à jour conditionnelle
 * passe en EXPIRED les suggestions en attente dont l'échéance est passée. Elle est idempotente et sûre
 * avec plusieurs instances, sans tâche planifiée ni verrou distribué (le projet n'a pas de ShedLock),
 * et personne d'autre ne lit cette table.
 */
@Service
public class ReassignmentSuggestionService {

    public static final ZoneId ZONE = IntegrationApiService.ZONE;
    /** Durée de validité par défaut d'une suggestion sur une mission déjà partie. */
    public static final Duration DEPARTED_VALIDITY = Duration.ofHours(2);
    static final int LIST_LIMIT = 200;

    public enum Status { REJECTED_BY_RULES, PENDING_DECISION, APPLIED, DISMISSED, EXPIRED }

    /** Application appelante. */
    public record Caller(UUID clientId, String name, Set<UUID> companies) {}

    /** Corps de submitReassignmentSuggestion (contrat : ReassignmentSuggestionInput). */
    public record SuggestionInput(UUID missionId, UUID suggestedVehicleId, UUID suggestedDriverId, String reason,
                                  BigDecimal confidence, OffsetDateTime expiresAt) {}

    /** Réponse à l'application cliente (contrat : ReassignmentSuggestion, champs en plus permis par la v1). */
    public record ClientView(UUID id, UUID missionId, String status, List<Check> checks, UUID suggestedVehicleId,
                             UUID suggestedDriverId, String reason, BigDecimal confidence, Instant expiresAt,
                             Instant createdAt, Instant decidedAt) {}

    /** Vue du gestionnaire (heures locales, comme le reste de /api/v1). */
    public record ManagerView(UUID id, UUID missionId, String missionCode, String missionStatus, UUID fleetId,
                              String clientName, UUID currentVehicleId, String currentVehiclePlate, UUID currentDriverId,
                              String currentDriverName, UUID suggestedVehicleId, String suggestedVehiclePlate,
                              UUID suggestedDriverId, String suggestedDriverName, String reason, BigDecimal confidence,
                              String status, List<Check> checks, LocalDateTime expiresAt, LocalDateTime createdAt,
                              UUID decidedBy, LocalDateTime decidedAt, String decisionNote, String correlationId) {}

    private final ReassignmentSuggestionStore store;
    private final SuggestionRules rules;
    private final AccessScopeService accessScope;
    private final AppNotifier notifier;
    private final ManageTripUseCase trips;
    private final TransactionalOperator tx;
    private Clock clock = Clock.system(ZONE);

    public ReassignmentSuggestionService(ReassignmentSuggestionStore store, SuggestionRules rules,
                                         AccessScopeService accessScope, AppNotifier notifier, ManageTripUseCase trips,
                                         ReactiveTransactionManager transactionManager) {
        this.store = store;
        this.rules = rules;
        this.accessScope = accessScope;
        this.notifier = notifier;
        this.trips = trips;
        this.tx = TransactionalOperator.create(transactionManager);
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    // ── Application cliente ──────────────────────────────────────────────────

    public Mono<ClientView> submit(Caller caller, SuggestionInput in, String correlationId) {
        return Mono.defer(() -> {
            validate(in);
            LocalDateTime now = now();
            LocalDateTime requestedExpiry = in.expiresAt() == null ? null
                    : in.expiresAt().atZoneSameInstant(ZONE).toLocalDateTime();
            if (requestedExpiry != null && !requestedExpiry.isAfter(now)) throw SuggestionErrors.expiryInPast();
            return store.mission(in.missionId())
                    .switchIfEmpty(Mono.error(IntegrationException.notFound("Mission")))
                    .flatMap(m -> visible(caller, m.companyId()).thenReturn(m))
                    .flatMap(m -> resource(caller, in.suggestedVehicleId(), store::vehicleOwner, "Véhicule")
                            .then(resource(caller, in.suggestedDriverId(), store::driverOwner, "Chauffeur"))
                            .thenReturn(m))
                    .flatMap(m -> {
                        if (!changes(m, in.suggestedVehicleId(), in.suggestedDriverId())) {
                            return Mono.error(SuggestionErrors.nothingChanges());
                        }
                        LocalDateTime expiresAt = requestedExpiry != null ? requestedExpiry : defaultExpiry(m, now);
                        return rules.evaluate(m, in.suggestedVehicleId(), in.suggestedDriverId())
                                .flatMap(checks -> {
                                    Status status = SuggestionRules.allPassed(checks)
                                            ? Status.PENDING_DECISION : Status.REJECTED_BY_RULES;
                                    Suggestion s = new Suggestion(UUID.randomUUID(), caller.clientId(), m.id(), m.fleetId(),
                                            m.companyId(), in.suggestedVehicleId(), in.suggestedDriverId(),
                                            in.reason().trim(), confidence(in.confidence()), status.name(), checks,
                                            expiresAt, null, null, null, correlation(correlationId), now);
                                    Mono<Void> notify = status == Status.PENDING_DECISION
                                            ? notifyReviewer(caller, m, s) : Mono.empty();
                                    return store.insert(s).then(notify).thenReturn(s);
                                });
                    })
                    .map(ReassignmentSuggestionService::clientView);
        });
    }

    /** Suggestion de l'application elle-même (une autre application reçoit 404). */
    public Mono<ClientView> getForClient(Caller caller, UUID id) {
        return store.expireDue(id, now())
                .then(Mono.defer(() -> store.find(id)))
                .map(Detailed::suggestion)
                .filter(s -> caller.clientId().equals(s.clientId()))
                .switchIfEmpty(Mono.error(SuggestionErrors.suggestionNotFound()))
                .flatMap(s -> visible(caller, s.companyId()).thenReturn(s))
                .map(ReassignmentSuggestionService::clientView);
    }

    /**
     * Échéance par défaut : le début de la mission (la suggestion a été calculée sur le planning d'avant
     * le départ ; une fois la mission partie, sa prémisse est dépassée). Mission déjà partie : 2 h, le temps
     * d'une relève ou d'un remplacement en route, au-delà la situation a changé.
     */
    static LocalDateTime defaultExpiry(Mission m, LocalDateTime now) {
        LocalDateTime start = m.slotStart();
        return !m.inProgress() && start.isAfter(now) ? start : now.plus(DEPARTED_VALIDITY);
    }

    // ── Gestionnaire ─────────────────────────────────────────────────────────

    public Flux<ManagerView> list(UUID userId, String status, UUID missionId) {
        return Flux.defer(() -> {
            String wanted = status(status);
            return store.expireDue(null, now())
                .thenMany(Flux.defer(() -> store.fleets(wanted, missionId)))
                .filterWhen(fleet -> canReview(userId, fleet))
                .collectList()
                .flatMapMany(fleets -> store.list(fleets, wanted, missionId, LIST_LIMIT))
                .map(ReassignmentSuggestionService::managerView);
        });
    }

    public Mono<ManagerView> get(UUID userId, UUID id) {
        return store.expireDue(id, now())
                .then(Mono.defer(() -> store.find(id)))
                .switchIfEmpty(Mono.error(SuggestionErrors.notFound()))
                .flatMap(d -> assertReviewer(userId, d.suggestion().fleetId()).thenReturn(d))
                .map(ReassignmentSuggestionService::managerView);
    }

    /**
     * Applique la suggestion avec les services de réaffectation de {@code TripService}, qui revérifient
     * toutes les règles sous verrou. En cas de refus, l'erreur métier remonte et la transaction est annulée :
     * la suggestion reste PENDING_DECISION.
     */
    public Mono<ManagerView> apply(UUID userId, UUID id) {
        return decide(userId, id, s -> {
            LocalDateTime now = now();
            return store.mission(s.tripId())
                    .switchIfEmpty(Mono.error(SuggestionErrors.notFound()))
                    .flatMap(m -> reassign(userId, m, s))
                    .then(Mono.defer(() -> store.decide(id, Status.APPLIED.name(), userId, now, null)))
                    .then();
        });
    }

    public Mono<ManagerView> dismiss(UUID userId, UUID id, String note) {
        String cleaned = note == null || note.isBlank() ? null : note.trim();
        if (cleaned != null && cleaned.length() > 500) return Mono.error(SuggestionErrors.noteTooLong());
        return decide(userId, id, s -> store.decide(id, Status.DISMISSED.name(), userId, now(), cleaned).then());
    }

    private Mono<ManagerView> decide(UUID userId, UUID id, java.util.function.Function<Suggestion, Mono<Void>> action) {
        Mono<Void> locked = Mono.defer(() -> store.lock(id))
                .switchIfEmpty(Mono.error(SuggestionErrors.notFound()))
                .flatMap(s -> assertReviewer(userId, s.fleetId()).thenReturn(s))
                .flatMap(s -> {
                    if (Status.EXPIRED.name().equals(s.status())) return Mono.error(SuggestionErrors.expired());
                    if (!Status.PENDING_DECISION.name().equals(s.status())) {
                        return Mono.error(SuggestionErrors.notPending(s.status()));
                    }
                    if (s.expiresAt() != null && !s.expiresAt().isAfter(now())) return Mono.error(SuggestionErrors.expired());
                    return action.apply(s);
                });
        return store.expireDue(id, now())
                .then(tx.transactional(locked))
                .then(Mono.defer(() -> get(userId, id)));
    }

    /** Un seul appel : véhicule seul, chauffeur seul, ou les deux ensemble (validés comme un tout). */
    private Mono<Void> reassign(UUID userId, Mission m, Suggestion s) {
        UUID vehicle = s.suggestedVehicleId() != null && !s.suggestedVehicleId().equals(m.vehicleId())
                ? s.suggestedVehicleId() : null;
        UUID driver = s.suggestedDriverId() != null && !s.suggestedDriverId().equals(m.driverId())
                ? s.suggestedDriverId() : null;
        if (vehicle != null && driver != null) {
            return trips.updateTrip(m.id(), new ManageTripUseCase.UpdateTripCommand(userId, vehicle, driver,
                    null, null, null, null, null, null, null, null, null, null, null, null)).then();
        }
        if (vehicle != null) return trips.updateTripVehicle(m.id(), vehicle, userId).then();
        if (driver != null) return trips.updateTripDriver(m.id(), driver, userId).then();
        return Mono.empty(); // déjà en place (changé entre-temps par le gestionnaire)
    }

    // ── Outils ───────────────────────────────────────────────────────────────

    static void validate(SuggestionInput in) {
        if (in == null || in.missionId() == null) throw SuggestionErrors.missionRequired();
        if (in.suggestedVehicleId() == null && in.suggestedDriverId() == null) throw SuggestionErrors.targetRequired();
        if (in.reason() == null || in.reason().isBlank() || in.reason().trim().length() > 1000) {
            throw SuggestionErrors.invalidReason();
        }
        if (in.confidence() != null
                && (in.confidence().compareTo(BigDecimal.ZERO) < 0 || in.confidence().compareTo(BigDecimal.ONE) > 0)) {
            throw SuggestionErrors.invalidConfidence();
        }
    }

    static boolean changes(Mission m, UUID vehicle, UUID driver) {
        return (vehicle != null && !vehicle.equals(m.vehicleId())) || (driver != null && !driver.equals(m.driverId()));
    }

    private static BigDecimal confidence(BigDecimal c) {
        return c == null ? null : c.setScale(3, RoundingMode.HALF_UP);
    }

    /** Même filtre que l'écho de l'en-tête (IntegrationCorrelationWebFilter) : 100 caractères imprimables. */
    static String correlation(String id) {
        if (id == null || id.isBlank() || id.length() > 100) return null;
        return id.chars().allMatch(c -> c >= 0x20 && c < 0x7f) ? id : null;
    }

    static String status(String status) {
        if (status == null || status.isBlank()) return null;
        String upper = status.trim().toUpperCase(Locale.ROOT);
        for (Status s : Status.values()) if (s.name().equals(upper)) return upper;
        throw SuggestionErrors.invalidStatus(status);
    }

    private static Mono<Void> visible(Caller caller, UUID companyId) {
        return companyId != null && caller.companies().contains(companyId)
                ? Mono.empty() : Mono.error(IntegrationException.outsideCompanies());
    }

    private static Mono<Void> resource(Caller caller, UUID id, java.util.function.Function<UUID, Mono<Owner>> owner,
                                       String what) {
        if (id == null) return Mono.empty();
        return owner.apply(id)
                .switchIfEmpty(Mono.error(IntegrationException.notFound(what)))
                .flatMap(o -> visible(caller, o.companyId()));
    }

    private Mono<Boolean> canReview(UUID userId, UUID fleetId) {
        return assertReviewer(userId, fleetId).thenReturn(true)
                .onErrorResume(SuggestionErrors.SuggestionException.class, e -> Mono.just(false));
    }

    private Mono<Void> assertReviewer(UUID userId, UUID fleetId) {
        if (fleetId == null) return Mono.error(SuggestionErrors.forbidden());
        return accessScope.assertFleetAccess(userId, fleetId)
                .onErrorMap(e -> e instanceof FleetException || e instanceof AccessDeniedException,
                        e -> SuggestionErrors.forbidden());
    }

    private Mono<Void> notifyReviewer(Caller caller, Mission m, Suggestion s) {
        return store.labels(s.suggestedVehicleId(), s.suggestedDriverId())
                .flatMap(labels -> {
                    List<String> parts = new ArrayList<>();
                    if (s.suggestedVehicleId() != null && !s.suggestedVehicleId().equals(m.vehicleId())) {
                        parts.add("véhicule " + Objects.requireNonNullElse(labels[0], "proposé"));
                    }
                    if (s.suggestedDriverId() != null && !s.suggestedDriverId().equals(m.driverId())) {
                        parts.add("chauffeur " + Objects.requireNonNullElse(labels[1], "proposé"));
                    }
                    String reason = s.reason().length() > 200 ? s.reason().substring(0, 200) + "…" : s.reason();
                    String message = caller.name() + " propose pour la mission " + Objects.requireNonNullElse(m.code(), "")
                            + " : " + String.join(", ", parts) + ". Motif : " + reason
                            + ". Toutes les règles FleetMan sont respectées ; à appliquer ou écarter.";
                    return store.reviewer(m.fleetId())
                            .flatMap(reviewer -> notifier.toUser(reviewer, null, "Suggestion de réaffectation", message,
                                    AppNotifier.Level.INFO, "REASSIGNMENT_SUGGESTED",
                                    AppNotifier.refs("tripId", m.id(), "suggestionId", s.id())));
                })
                .onErrorResume(e -> Mono.empty());
    }

    static ClientView clientView(Suggestion s) {
        return new ClientView(s.id(), s.tripId(), s.status(), s.checks(), s.suggestedVehicleId(), s.suggestedDriverId(),
                s.reason(), s.confidence(), instant(s.expiresAt()), instant(s.createdAt()), instant(s.decidedAt()));
    }

    static ManagerView managerView(Detailed d) {
        Suggestion s = d.suggestion();
        return new ManagerView(s.id(), s.tripId(), d.missionCode(), d.missionStatus(), s.fleetId(), d.clientName(),
                d.currentVehicleId(), d.currentVehiclePlate(), d.currentDriverId(), d.currentDriverName(),
                s.suggestedVehicleId(), d.suggestedVehiclePlate(), s.suggestedDriverId(), d.suggestedDriverName(),
                s.reason(), s.confidence(), s.status(), s.checks(), s.expiresAt(), s.createdAt(), s.decidedBy(),
                s.decidedAt(), s.decisionNote(), s.correlationId());
    }

    private static Instant instant(LocalDateTime t) {
        return t == null ? null : t.atZone(ZONE).toInstant();
    }
}
