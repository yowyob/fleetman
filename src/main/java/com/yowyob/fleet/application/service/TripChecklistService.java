package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder;
import com.yowyob.fleet.domain.exception.TripChecklistException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.TripChecklistRules;
import com.yowyob.fleet.domain.model.TripChecklistRules.Answer;
import com.yowyob.fleet.domain.model.TripChecklistRules.State;
import com.yowyob.fleet.domain.model.TripChecklistRules.Verdict;
import com.yowyob.fleet.domain.model.VehicleLifecycle;
import com.yowyob.fleet.domain.ports.out.VehiclePersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripChecklistEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripChecklistItemEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripChecklistItemR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripChecklistR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleTypeR2dbcRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Check-list avant départ d'un trajet planifié.
 *
 * Remplie par le chauffeur du trajet (mobile) ou par un gestionnaire de la flotte à sa place (web),
 * à partir de 12 h avant le départ prévu et jusqu'au départ (la dernière remplace la précédente et
 * remet la décision à zéro). Elle est liée au véhicule contrôlé. Effet sur le départ :
 * sans check-list valable, départ refusé sauf contournement motivé du gestionnaire ; OK ou défauts
 * mineurs, départ permis ; défaut grave, départ bloqué jusqu'à la décision du gestionnaire (départ
 * autorisé, ou véhicule immobilisé par le chemin d'immobilisation habituel).
 */
@Service
@RequiredArgsConstructor
public class TripChecklistService {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("dd/MM/yyyy 'à' HH:mm");
    private static final int MAX_STATES = 300;

    public record SubmitCommand(List<Answer> items, LocalDateTime filledAt) {}

    public record ItemView(String itemCode, String label, String status, String severity, String comment, String photoUrl) {}

    public record ChecklistView(UUID id, UUID vehicleId, UUID trailerId, boolean valid, UUID filledBy, String filledByRole,
                                LocalDateTime filledAt, String result, String decision, UUID decidedBy,
                                LocalDateTime decidedAt, String decisionReason, List<ItemView> items) {}

    public record WaiverView(UUID waivedBy, LocalDateTime waivedAt, String reason) {}

    /** Tout ce qu'il faut pour afficher la carte : état, départ permis, motif du blocage, check-list, contournement. */
    public record TripChecklistView(UUID tripId, String tripStatus, UUID tripVehicleId, LocalDateTime opensAt,
                                    boolean canFill, String state, boolean departureAllowed, String blockReason,
                                    String blockCode, WaiverView waiver, ChecklistView checklist,
                                    UUID tripTrailerId, String vehicleTypeCode,
                                    List<TripChecklistRules.Item> expectedItems) {}

    /** Indicateur de la liste des trajets. */
    public record StateSummary(UUID tripId, String state, boolean departureAllowed) {}

    private final TripR2dbcRepository trips;
    private final TripChecklistR2dbcRepository checklists;
    private final TripChecklistItemR2dbcRepository items;
    private final VehicleLocalR2dbcRepository vehicles;
    /** Type du véhicule : fixe la liste des points (moto, bus, poids lourd, léger). */
    private final VehicleTypeR2dbcRepository types;
    private final VehiclePersistencePort vehiclePersistence;
    private final AccessScopeService accessScope;
    private final DatabaseClient db;
    private final TripChecklistNotifier notifier;
    /** Événements des applications clientes (véhicule immobilisé). */
    private final IntegrationEventRecorder events;

    private record Actor(UUID localId, boolean driver) {}

    // ── Lecture ──────────────────────────────────────────────────────────────

    public Mono<TripChecklistView> get(UUID tripId, UUID actorId) {
        return access(tripId, actorId, false).flatMap(ctx -> view(ctx.trip()));
    }

    /** États de plusieurs trajets (liste des trajets planifiés) ; les trajets hors périmètre sont ignorés. */
    public Flux<StateSummary> states(Collection<UUID> tripIds, UUID actorId) {
        List<UUID> ids = tripIds == null ? List.of() : tripIds.stream().distinct().limit(MAX_STATES).toList();
        if (ids.isEmpty()) return Flux.empty();
        return trips.findAllById(ids)
                .filter(t -> "SCHEDULED".equals(t.getStatus()))
                .concatMap(t -> accessScope.assertTripFleetAccess(actorId, t.getFleetId()).thenReturn(t)
                        .onErrorResume(e -> Mono.empty()))
                .collectList()
                .flatMapMany(visible -> {
                    if (visible.isEmpty()) return Flux.empty();
                    List<UUID> visibleIds = visible.stream().map(TripEntity::getId).toList();
                    return Mono.zip(
                                    checklists.findAllByTripIdIn(visibleIds).collectMap(TripChecklistEntity::getTripId),
                                    waivedTrips(visibleIds))
                            .flatMapMany(t -> Flux.fromIterable(visible).map(trip -> {
                                TripChecklistEntity c = t.getT1().get(trip.getId());
                                Verdict v = verdict(trip, c, t.getT2().contains(trip.getId()));
                                return new StateSummary(trip.getId(), v.state().name(), v.departureAllowed());
                            }));
                });
    }

    // ── Garde du départ (appelée par TripService.startTrip) ─────────────────

    public Mono<Void> assertDepartureAllowed(TripEntity trip) {
        return Mono.zip(
                        checklists.findByTripId(trip.getId()).map(Optional::of).defaultIfEmpty(Optional.empty()),
                        waiver(trip.getId()).map(Optional::of).defaultIfEmpty(Optional.empty()))
                .flatMap(t -> {
                    Verdict v = verdict(trip, t.getT1().orElse(null), t.getT2().isPresent());
                    TripChecklistException error = TripChecklistRules.blockingError(v.state());
                    return error != null ? Mono.<Void>error(error) : Mono.<Void>empty();
                });
    }

    // ── Remplissage ──────────────────────────────────────────────────────────

    @Transactional
    public Mono<TripChecklistView> submit(UUID tripId, UUID actorId, SubmitCommand cmd) {
        return trips.findById(tripId)
                .switchIfEmpty(Mono.error(TripException.notFound(tripId)))
                .flatMap(trip -> typeCode(trip).map(code -> TripChecklistRules.itemsFor(code, trip.getTrailerId() != null)))
                .flatMap(expected -> Mono.fromCallable(() -> TripChecklistRules.evaluate(expected, cmd != null ? cmd.items() : null)))
                .flatMap(evaluation -> submit(tripId, actorId, cmd, evaluation));
    }

    private Mono<TripChecklistView> submit(UUID tripId, UUID actorId, SubmitCommand cmd,
                                           TripChecklistRules.Evaluation evaluation) {
        return access(tripId, actorId, false).flatMap(ctx -> {
            TripEntity trip = ctx.trip();
            if (!"SCHEDULED".equals(trip.getStatus())) {
                return Mono.error(TripChecklistException.tripNotScheduled());
            }
            LocalDateTime now = LocalDateTime.now().withNano(0);
            LocalDateTime opensAt = opensAt(trip);
            if (now.isBefore(opensAt)) {
                return Mono.error(TripChecklistException.notOpenYet(opensAt.format(WHEN)));
            }
            // Saisie hors ligne : l'heure de remplissage reste bornée entre l'ouverture et maintenant.
            LocalDateTime filledAt = cmd.filledAt() != null ? cmd.filledAt().withNano(0) : now;
            if (filledAt.isBefore(opensAt) || filledAt.isAfter(now.plusMinutes(5))) {
                return Mono.error(TripChecklistException.invalidFilledAt());
            }
            return checklists.findByTripId(tripId)
                    .defaultIfEmpty(newChecklist(tripId))
                    .flatMap(c -> {
                        boolean existing = !c.isNew();
                        c.setVehicleId(trip.getVehicleId());
                        c.setTrailerId(trip.getTrailerId());
                        c.setFilledBy(ctx.actor().localId());
                        c.setFilledByRole(ctx.actor().driver() ? "DRIVER" : "MANAGER");
                        c.setFilledAt(filledAt);
                        c.setResult(evaluation.result());
                        // Nouvelle check-list : la décision précédente ne vaut plus.
                        c.setDecision(null);
                        c.setDecidedBy(null);
                        c.setDecidedAt(null);
                        c.setDecisionReason(null);
                        c.setUpdatedAt(now);
                        Mono<Integer> clear = existing ? items.deleteAllByChecklistId(c.getId()) : Mono.just(0);
                        return clear.then(checklists.save(c))
                                .flatMap(saved -> items.saveAll(toItems(saved.getId(), evaluation.answers())).then()
                                        .then(notifier.submitted(trip, saved, defects(evaluation.answers()), ctx.actor().localId()))
                                        .thenReturn(saved));
                    })
                    .then(view(trip));
        });
    }

    // ── Décision du gestionnaire sur un défaut grave ────────────────────────

    @Transactional
    public Mono<TripChecklistView> decide(UUID tripId, UUID actorId, String decision, String reason) {
        String d = decision == null ? null : decision.trim().toUpperCase(java.util.Locale.ROOT);
        if (d == null || !TripChecklistRules.DECISIONS.contains(d)) {
            return Mono.error(TripChecklistException.invalidDecision());
        }
        return Mono.fromCallable(() -> TripChecklistRules.requireReason(reason))
                .flatMap(why -> decideChecked(tripId, actorId, d, why));
    }

    private Mono<TripChecklistView> decideChecked(UUID tripId, UUID actorId, String d, String why) {
        return access(tripId, actorId, true).flatMap(ctx -> {
            TripEntity trip = ctx.trip();
            if (!"SCHEDULED".equals(trip.getStatus())) {
                return Mono.error(TripChecklistException.tripNotScheduled());
            }
            return checklists.findByTripId(tripId)
                    .switchIfEmpty(Mono.error(TripChecklistException.noDecisionExpected()))
                    .flatMap(c -> {
                        Verdict v = verdict(trip, c, false);
                        if (v.state() != State.MAJOR_PENDING) {
                            return Mono.<TripChecklistEntity>error(TripChecklistException.noDecisionExpected());
                        }
                        Mono<Void> effect = TripChecklistRules.VEHICLE_IMMOBILIZED.equals(d)
                                ? immobilizeDefective(trip, c, why)
                                : Mono.empty();
                        return effect.then(Mono.defer(() -> {
                            LocalDateTime now = LocalDateTime.now().withNano(0);
                            c.setDecision(d);
                            c.setDecidedBy(ctx.actor().localId());
                            c.setDecidedAt(now);
                            c.setDecisionReason(why);
                            c.setUpdatedAt(now);
                            c.setNew(false);
                            return checklists.save(c);
                        }));
                    })
                    .flatMap(saved -> notifier.decided(trip, d, why, ctx.actor().localId()))
                    .then(view(trip));
        });
    }

    /**
     * Immobilise ce qui a un défaut grave : le véhicule, la remorque attelée, ou les deux.
     * Sans point identifié (ancienne check-list), le véhicule.
     */
    private Mono<Void> immobilizeDefective(TripEntity trip, TripChecklistEntity c, String reason) {
        return items.findAllByChecklistIdOrderBySortOrder(c.getId())
                .filter(i -> TripChecklistRules.DEFECT.equals(i.getStatus()) && TripChecklistRules.MAJOR.equals(i.getSeverity()))
                .map(i -> TripChecklistRules.isTrailerItem(i.getItemCode()))
                .collect(java.util.stream.Collectors.toSet())
                .flatMap(onTrailer -> {
                    boolean trailer = onTrailer.contains(true) && c.getTrailerId() != null;
                    boolean vehicle = onTrailer.contains(false) || !trailer;
                    return (vehicle ? immobilize(trip, trip.getVehicleId(), reason) : Mono.<Void>empty())
                            .then(trailer ? immobilize(trip, c.getTrailerId(), reason) : Mono.<Void>empty());
                });
    }

    /** Chemin d'immobilisation habituel du véhicule (statut IMMOBILIZED motivé, événement publié). */
    private Mono<Void> immobilize(TripEntity trip, UUID vehicleId, String reason) {
        return vehicles.findById(vehicleId)
                .filter(v -> v.getDeletedAt() == null)
                .switchIfEmpty(Mono.error(TripChecklistException.cannotImmobilize("véhicule introuvable")))
                .flatMap(vehicle -> {
                    String before = vehicle.getStatus();
                    if (VehicleLifecycle.RETIRED.equals(before)) {
                        return Mono.<Void>error(TripChecklistException.cannotImmobilize("le véhicule est retiré du parc"));
                    }
                    return trips.existsInProgressTripForVehicle(vehicleId, trip.getId())
                            .flatMap(busy -> {
                                if (Boolean.TRUE.equals(busy)) {
                                    return Mono.<Void>error(TripChecklistException.cannotImmobilize(
                                            "le véhicule est en cours de trajet, attendez son retour"));
                                }
                                String statusReason = "Check-list avant départ " + code(trip) + " : " + reason;
                                return vehiclePersistence.updateLifecycle(vehicleId, VehicleLifecycle.IMMOBILIZED,
                                                statusReason, null, null, null, null)
                                        .then(events.vehicleStatusChanged(vehicleId, before, VehicleLifecycle.IMMOBILIZED, statusReason));
                            });
                });
    }

    // ── Contournement : départ sans check-list ──────────────────────────────

    @Transactional
    public Mono<TripChecklistView> waive(UUID tripId, UUID actorId, String reason) {
        return Mono.fromCallable(() -> TripChecklistRules.requireReason(reason))
                .flatMap(why -> waiveChecked(tripId, actorId, why));
    }

    private Mono<TripChecklistView> waiveChecked(UUID tripId, UUID actorId, String why) {
        return access(tripId, actorId, true).flatMap(ctx -> {
            TripEntity trip = ctx.trip();
            if (!"SCHEDULED".equals(trip.getStatus())) {
                return Mono.error(TripChecklistException.tripNotScheduled());
            }
            return checklists.findByTripId(tripId).map(Optional::of).defaultIfEmpty(Optional.empty())
                    .flatMap(existing -> {
                        TripChecklistEntity c = existing.orElse(null);
                        Verdict v = verdict(trip, c, false);
                        if (v.state() != State.MISSING && v.state() != State.OUTDATED) {
                            return Mono.<Void>error(TripChecklistException.waiverNotApplicable());
                        }
                        return db.sql("""
                                        UPDATE fleet.trips SET checklist_waived_by = :by, checklist_waived_at = :at,
                                               checklist_waived_reason = :reason WHERE id = :id
                                        """)
                                .bind("by", ctx.actor().localId())
                                .bind("at", LocalDateTime.now().withNano(0))
                                .bind("reason", why)
                                .bind("id", tripId)
                                .fetch().rowsUpdated()
                                .then(notifier.waived(trip, why, ctx.actor().localId()));
                    })
                    .then(view(trip));
        });
    }

    // ── Outils ───────────────────────────────────────────────────────────────

    private record Context(TripEntity trip, Actor actor) {}

    /** Chauffeur du trajet (sauf {@code managerOnly}) ou gestionnaire de sa flotte. */
    private Mono<Context> access(UUID tripId, UUID actorId, boolean managerOnly) {
        return trips.findById(tripId)
                .switchIfEmpty(Mono.error(TripException.notFound(tripId)))
                .flatMap(trip -> accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId).flatMap(localId -> {
                    if (!managerOnly && (localId.equals(trip.getDriverId()) || actorId.equals(trip.getDriverId()))) {
                        return Mono.just(new Context(trip, new Actor(localId, true)));
                    }
                    return accessScope.assertTripFleetAccess(actorId, trip.getFleetId())
                            .onErrorMap(e -> !(e instanceof TripChecklistException) && !managerOnly,
                                    e -> TripChecklistException.forbidden())
                            .thenReturn(new Context(trip, new Actor(localId, false)));
                }));
    }

    private Mono<TripChecklistView> view(TripEntity trip) {
        return trips.findById(trip.getId()).defaultIfEmpty(trip).flatMap(current -> Mono.zip(
                        checklists.findByTripId(current.getId()).map(Optional::of).defaultIfEmpty(Optional.empty()),
                        waiver(current.getId()).map(Optional::of).defaultIfEmpty(Optional.empty()))
                .flatMap(t -> {
                    TripChecklistEntity c = t.getT1().orElse(null);
                    WaiverView w = t.getT2().orElse(null);
                    Mono<List<ItemView>> itemViews = c == null ? Mono.just(List.of())
                            : items.findAllByChecklistIdOrderBySortOrder(c.getId())
                                    .map(i -> new ItemView(i.getItemCode(), TripChecklistRules.label(i.getItemCode()),
                                            i.getStatus(), i.getSeverity(), i.getComment(), i.getPhotoUrl()))
                                    .collectList();
                    return Mono.zip(itemViews, typeCode(current))
                            .map(z -> toView(current, c, w, z.getT1(), z.getT2()));
                }));
    }

    private TripChecklistView toView(TripEntity trip, TripChecklistEntity c, WaiverView w, List<ItemView> list,
                                     String typeCode) {
        Verdict v = verdict(trip, c, w != null);
        boolean scheduled = "SCHEDULED".equals(trip.getStatus());
        LocalDateTime opensAt = opensAt(trip);
        TripChecklistException block = scheduled ? TripChecklistRules.blockingError(v.state()) : null;
        ChecklistView cv = c == null ? null : new ChecklistView(c.getId(), c.getVehicleId(), c.getTrailerId(),
                c.getVehicleId() != null && c.getVehicleId().equals(trip.getVehicleId())
                        && java.util.Objects.equals(c.getTrailerId(), trip.getTrailerId()),
                c.getFilledBy(), c.getFilledByRole(), c.getFilledAt(), c.getResult(), c.getDecision(),
                c.getDecidedBy(), c.getDecidedAt(), c.getDecisionReason(), list);
        return new TripChecklistView(trip.getId(), trip.getStatus(), trip.getVehicleId(), opensAt,
                scheduled && !LocalDateTime.now().isBefore(opensAt), v.state().name(),
                !scheduled || v.departureAllowed(),
                block != null ? block.getMessage() : null, block != null ? block.getBusinessCode() : null, w, cv,
                trip.getTrailerId(), typeCode.isEmpty() ? null : typeCode,
                TripChecklistRules.itemsFor(typeCode, trip.getTrailerId() != null));
    }

    /** Code du type du véhicule du trajet (vide si inconnu : liste d'un véhicule léger). */
    private Mono<String> typeCode(TripEntity trip) {
        if (trip.getVehicleId() == null) return Mono.just("");
        return vehicles.findById(trip.getVehicleId())
                .filter(v -> v.getVehicleTypeId() != null)
                .flatMap(v -> types.findById(v.getVehicleTypeId()))
                .map(t -> t.getCode() != null ? t.getCode() : "")
                .defaultIfEmpty("");
    }

    private static Verdict verdict(TripEntity trip, TripChecklistEntity c, boolean waived) {
        return TripChecklistRules.verdict(trip.getVehicleId(), trip.getTrailerId(), c != null ? c.getVehicleId() : null,
                c != null ? c.getTrailerId() : null, c != null ? c.getResult() : null,
                c != null ? c.getDecision() : null, waived);
    }

    private Mono<WaiverView> waiver(UUID tripId) {
        return db.sql("""
                        SELECT checklist_waived_by, checklist_waived_at, checklist_waived_reason
                        FROM fleet.trips WHERE id = :id AND checklist_waived_at IS NOT NULL
                        """)
                .bind("id", tripId)
                .map((row, meta) -> new WaiverView(row.get("checklist_waived_by", UUID.class),
                        row.get("checklist_waived_at", LocalDateTime.class), row.get("checklist_waived_reason", String.class)))
                .one();
    }

    private Mono<java.util.Set<UUID>> waivedTrips(List<UUID> tripIds) {
        return db.sql("SELECT id FROM fleet.trips WHERE id = ANY(:ids) AND checklist_waived_at IS NOT NULL")
                .bind("ids", tripIds.toArray(new UUID[0]))
                .map((row, meta) -> row.get("id", UUID.class))
                .all()
                .collect(Collectors.toCollection(LinkedHashSet::new))
                .map(s -> (java.util.Set<UUID>) s);
    }

    private static LocalDateTime opensAt(TripEntity trip) {
        return TripChecklistRules.opensAt(ResourceAvailabilityService.slotStart(trip.getStartDate(), trip.getStartTime()));
    }

    private static TripChecklistEntity newChecklist(UUID tripId) {
        TripChecklistEntity c = new TripChecklistEntity();
        c.setId(UUID.randomUUID());
        c.setTripId(tripId);
        c.setCreatedAt(LocalDateTime.now().withNano(0));
        c.setNew(true);
        return c;
    }

    private static List<TripChecklistItemEntity> toItems(UUID checklistId, List<Answer> answers) {
        List<TripChecklistItemEntity> out = new ArrayList<>();
        for (int i = 0; i < answers.size(); i++) {
            Answer a = answers.get(i);
            TripChecklistItemEntity e = new TripChecklistItemEntity();
            e.setId(UUID.randomUUID());
            e.setChecklistId(checklistId);
            e.setItemCode(a.itemCode());
            e.setStatus(a.status());
            e.setSeverity(a.severity());
            e.setComment(a.comment());
            e.setPhotoUrl(a.photoUrl());
            e.setSortOrder(i);
            e.setNew(true);
            out.add(e);
        }
        return out;
    }

    private static List<String> defects(List<Answer> answers) {
        return answers.stream()
                .filter(a -> TripChecklistRules.DEFECT.equals(a.status()))
                .map(a -> TripChecklistRules.label(a.itemCode()).toLowerCase(java.util.Locale.ROOT)
                        + (TripChecklistRules.MAJOR.equals(a.severity()) ? " (grave)" : ""))
                .toList();
    }

    private static String code(TripEntity trip) {
        return trip.getTripCode() != null ? trip.getTripCode() : "";
    }
}
