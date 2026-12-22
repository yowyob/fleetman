package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.TripRepeatException;
import com.yowyob.fleet.domain.model.Trip;
import com.yowyob.fleet.domain.model.TripBlueprint;
import com.yowyob.fleet.domain.model.TripRecurrence;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Trajets répétés : trame d'un trajet (duplication), répétition sur plusieurs dates en série,
 * annulation des trajets à venir d'une série, modèles de trajet par flotte.
 * Toute création passe par {@link ManageTripUseCase#createTrip} : ses règles (créneau, permis,
 * conformité, flotte, forfait) s'appliquent à chaque occurrence, une par une.
 */
@Service
public class TripRepeatService {

    private static final Logger log = LoggerFactory.getLogger(TripRepeatService.class);

    public static final int MAX_TEMPLATES_PER_FLEET = 100;
    public static final int MAX_NAME_LENGTH = 80;

    private final ManageTripUseCase trips;
    private final TripRepeatStore store;
    private final AccessScopeService accessScope;
    private final TripAvailabilityService availability;
    private final Clock clock;
    /** Équipage (084) : copié dans la trame et sur chaque trajet répété ; absent des tests unitaires. */
    private TripCrewService crew;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCrew(TripCrewService crew) {
        this.crew = crew;
    }

    /** Récapitulatif unique des trajets créés par une répétition ; absent des tests unitaires. */
    private TripNotifier notifier;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNotifier(TripNotifier notifier) {
        this.notifier = notifier;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TripRepeatService(ManageTripUseCase trips, TripRepeatStore store, AccessScopeService accessScope,
                             TripAvailabilityService availability) {
        // Heures des trajets en heure locale du serveur (comme TripService).
        this(trips, store, accessScope, availability, Clock.systemDefaultZone());
    }

    TripRepeatService(ManageTripUseCase trips, TripRepeatStore store, AccessScopeService accessScope,
                      TripAvailabilityService availability, Clock clock) {
        this.trips = trips;
        this.store = store;
        this.accessScope = accessScope;
        this.availability = availability;
        this.clock = clock;
    }

    // ── Vues ─────────────────────────────────────────────────────────────────

    /** Ressources proposées re-vérifiées sur un créneau ; un motif explique chaque indisponibilité. */
    public record ResourceCheck(LocalDate startDate, LocalTime startTime, LocalDateTime scheduledReturn,
                                UUID vehicleId, boolean vehicleAvailable, String vehicleIssue,
                                UUID driverId, boolean driverAvailable, String driverIssue) {}

    public record TripTemplateView(UUID sourceTripId, String sourceTripCode, String sourceStatus, UUID fleetId,
                                   TripBlueprint content, ResourceCheck resourceCheck) {}

    public record TemplateView(UUID id, UUID fleetId, String fleetName, String name, TripBlueprint content,
                               UUID sourceTripId, LocalDateTime createdAt, LocalDateTime updatedAt,
                               boolean canEdit, ResourceCheck resourceCheck) {}

    public record RepeatCommand(List<LocalDate> dates, TripRecurrence.Rule rule, Set<DayOfWeek> daysOfWeek,
                                LocalDate from, LocalDate until, LocalTime startTime, Boolean keepResources) {}

    public record Occurrence(LocalDate date, LocalTime startTime, String outcome, UUID tripId, String tripCode,
                             String code, String reason) {}

    public record RepeatReport(UUID seriesId, int requested, int created, int refused, List<Occurrence> occurrences) {}

    public record SeriesView(UUID seriesId, UUID sourceTripId, List<TripRepeatStore.SeriesTrip> trips, int upcoming) {}

    public record CancelOutcome(UUID tripId, String tripCode, LocalDate startDate, String outcome, String code,
                                String reason) {}

    public record CancelReport(UUID seriesId, int cancelled, int failed, List<CancelOutcome> trips) {}

    // ── Trame d'un trajet (dupliquer) ────────────────────────────────────────

    public Mono<TripTemplateView> tripTemplate(UUID tripId, UUID actorId, LocalDate date, LocalTime time) {
        return trips.getTripById(tripId, actorId)
                .flatMap(trip -> blueprintOf(trip).flatMap(bp -> check(actorId, trip.getFleetId(), bp, date, time)
                        .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                        .map(c -> new TripTemplateView(trip.getId(), trip.getTripCode(),
                                trip.getStatus() != null ? trip.getStatus().name() : null, trip.getFleetId(), bp,
                                c.orElse(null)))));
    }

    private Mono<TripBlueprint> blueprintOf(Trip trip) {
        TripBlueprint bp = TripBlueprint.fromTrip(trip);
        if (bp.stops().isEmpty()) return Mono.error(TripRepeatException.emptyPlan());
        // Remorque attelée au trajet d'origine (085) : reprise sur les copies.
        if (trip.getTrailerId() != null) {
            Map<String, Object> trailer = new LinkedHashMap<>();
            trailer.put("trailerId", trip.getTrailerId().toString());
            trailer.put("plate", trip.getTrailerPlate());
            bp.extensions().put(TRAILER_EXTENSION, trailer);
        }
        if (crew == null) return Mono.just(bp);
        // Équipiers actifs du trajet d'origine (rôle, chauffeur de la flotte ou personne externe).
        return crew.activeMembers(trip.getId())
                .map(m -> {
                    Map<String, Object> member = new LinkedHashMap<>();
                    member.put("role", m.role());
                    member.put("driverId", m.driverId() != null ? m.driverId().toString() : null);
                    member.put("fullName", m.fullName());
                    member.put("phone", m.phone());
                    return member;
                })
                .collectList()
                .map(members -> {
                    if (!members.isEmpty()) bp.extensions().put(CREW_EXTENSION, members);
                    return bp;
                });
    }

    /** Clé de la trame qui porte l'équipage : liste de {role, driverId, fullName, phone}. */
    public static final String CREW_EXTENSION = "crew";

    /** Clé de la trame qui porte la remorque attelée : {trailerId, plate}. */
    public static final String TRAILER_EXTENSION = "trailer";

    /** Attelage (085) : injecté à part, absent des tests unitaires. */
    private TripCouplingService coupling;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCoupling(TripCouplingService coupling) {
        this.coupling = coupling;
    }

    /** Attelle au trajet créé la remorque de la trame ; un refus est rapporté sans défaire le trajet. */
    private Mono<List<String>> copyTrailer(TripBlueprint bp, UUID tripId, UUID actorId) {
        Object raw = bp.extensions().get(TRAILER_EXTENSION);
        if (coupling == null || !(raw instanceof Map<?, ?> m) || m.get("trailerId") == null) return Mono.just(List.of());
        UUID trailerId;
        try {
            trailerId = UUID.fromString(String.valueOf(m.get("trailerId")));
        } catch (IllegalArgumentException e) {
            return Mono.just(List.of());
        }
        String plate = m.get("plate") != null ? String.valueOf(m.get("plate")) : "remorque";
        return coupling.attach(tripId, actorId, trailerId)
                .then(Mono.just(List.<String>of()))
                .onErrorResume(e -> Mono.just(List.of(plate + " non attelée : " + e.getMessage())));
    }

    /**
     * Ajoute à un trajet créé l'équipage de la trame. Chaque équipier passe les contrôles habituels ;
     * un refus ne défait pas le trajet : il est rapporté (motif) pour que le gestionnaire complète.
     */
    private Mono<List<String>> copyCrew(TripBlueprint bp, UUID tripId, UUID actorId,
                                        java.util.function.BiConsumer<UUID, String> onAdded) {
        Object raw = bp.extensions().get(CREW_EXTENSION);
        if (crew == null || !(raw instanceof List<?> list) || list.isEmpty()) return Mono.just(List.of());
        return Flux.fromIterable(list)
                .filter(Map.class::isInstance)
                .map(Map.class::cast)
                .concatMap(m -> {
                    Object driver = m.get("driverId");
                    var cmd = new TripCrewService.AddCommand(String.valueOf(m.get("role")),
                            driver != null ? UUID.fromString(String.valueOf(driver)) : null,
                            m.get("fullName") != null ? String.valueOf(m.get("fullName")) : null,
                            m.get("phone") != null ? String.valueOf(m.get("phone")) : null);
                    String who = cmd.fullName() != null ? cmd.fullName() : "équipier";
                    return crew.add(tripId, actorId, cmd)
                            .doOnNext(added -> { if (added.driverId() != null) onAdded.accept(added.driverId(), added.role()); })
                            .then(Mono.<String>empty())
                            .onErrorResume(e -> Mono.just(who + " non ajouté : " + e.getMessage()));
                })
                .collectList();
    }

    /**
     * Le véhicule et le chauffeur proposés sont-ils libres sur ce créneau (mêmes règles que le
     * planning : état, conformité, absences, permis, trajets et postes) ? Vide sans date.
     */
    public Mono<ResourceCheck> check(UUID actorId, UUID fleetId, TripBlueprint bp, LocalDate date, LocalTime time) {
        if (date == null) return Mono.empty();
        LocalDateTime start = bp.slotStart(date, time);
        LocalDateTime end = bp.slotEnd(start);
        UUID vehicle = bp.vehicleId();
        UUID driver = bp.driverId();
        var general = availability.find(actorId, new TripAvailabilityService.Query(start, end, fleetId, null, null, null));
        return general.flatMap(all -> {
            var vehicleOption = vehicle == null ? null
                    : all.vehicles().stream().filter(v -> v.id().equals(vehicle)).findFirst().orElse(null);
            boolean driverFree = driver != null && all.drivers().stream().anyMatch(d -> d.id().equals(driver));
            String vehicleIssue = vehicle == null ? "Aucun véhicule proposé."
                    : vehicleOption == null ? "Le véhicule proposé n'est pas libre sur ce créneau (déjà engagé, en "
                    + "maintenance, immobilisé, non conforme ou hors de la flotte) : choisissez-en un autre."
                    : vehicleOption.reservedForDriverId() != null && !vehicleOption.reservedForDriverId().equals(driver)
                    ? "Le véhicule proposé est en poste avec un autre chauffeur sur ce créneau." : null;
            String driverIssue = driver == null ? "Aucun chauffeur proposé."
                    : !driverFree ? "Le chauffeur proposé n'est pas libre sur ce créneau (déjà engagé, absent, "
                    + "permis ou dossier non conforme, ou hors de la flotte) : choisissez-en un autre." : null;
            if (vehicleIssue != null || driverIssue != null) {
                return Mono.just(new ResourceCheck(start.toLocalDate(), start.toLocalTime(), end, vehicle,
                        vehicleIssue == null, vehicleIssue, driver, driverIssue == null, driverIssue));
            }
            // Les deux sont libres : le chauffeur peut-il conduire CE véhicule (permis) ?
            return availability.find(actorId, new TripAvailabilityService.Query(start, end, fleetId, vehicle, null, null))
                    .map(pinned -> {
                        boolean ok = pinned.drivers().stream().anyMatch(d -> d.id().equals(driver));
                        return new ResourceCheck(start.toLocalDate(), start.toLocalTime(), end, vehicle, true, null,
                                driver, ok, ok ? null
                                : "Le chauffeur proposé ne peut pas conduire ce véhicule sur ce créneau (permis).");
                    });
        });
    }

    // ── Répéter ──────────────────────────────────────────────────────────────

    public Mono<RepeatReport> repeat(UUID tripId, UUID actorId, RepeatCommand cmd) {
        if (cmd == null) return Mono.error(TripRepeatException.invalidRequest("Requête de répétition vide."));
        if (Boolean.FALSE.equals(cmd.keepResources())) return Mono.error(TripRepeatException.resourcesRequired());
        final List<LocalDate> dates;
        try {
            dates = TripRecurrence.expand(cmd.dates(), cmd.rule(), cmd.daysOfWeek(), cmd.from(), cmd.until());
        } catch (TripRepeatException e) {
            return Mono.error(e);
        }
        return trips.getTripById(tripId, actorId).flatMap(source -> blueprintOf(source).flatMap(bp ->
                accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId).flatMap(localId -> {
                    UUID seriesId = UUID.randomUUID();
                    AtomicBoolean seriesSaved = new AtomicBoolean(false);
                    Map<String, Object> rule = ruleJson(cmd, dates);
                    LocalDateTime now = LocalDateTime.now(clock);
                    // Équipiers ajoutés, par chauffeur (rôle, trajets) : pour leur récapitulatif.
                    Map<UUID, String> crewRoles = new LinkedHashMap<>();
                    Map<UUID, List<UUID>> crewTrips = new LinkedHashMap<>();
                    java.util.function.BiConsumer<UUID, String> onAdded = (driverId, role) -> crewRoles.putIfAbsent(driverId, role);
                    return Flux.fromIterable(dates)
                            .concatMap(date -> occurrence(source, bp, date, cmd.startTime(), actorId, now,
                                            (driverId, role, tripId2) -> {
                                                onAdded.accept(driverId, role);
                                                crewTrips.computeIfAbsent(driverId, k -> new java.util.ArrayList<>()).add(tripId2);
                                            })
                                    .flatMap(o -> !"CREATED".equals(o.outcome()) ? Mono.just(o)
                                            : (seriesSaved.compareAndSet(false, true)
                                                    ? store.insertSeries(seriesId, source.getFleetId(), source.getId(), rule, localId)
                                                    : Mono.<Void>empty())
                                            .then(store.attachToSeries(o.tripId(), seriesId))
                                            .thenReturn(o)))
                            .collectList()
                            .flatMap(list -> summarize(list, source.getDriverId(), crewRoles, crewTrips, actorId)
                                    .thenReturn(list))
                            // Une notification par trajet serait du bruit (jusqu'à 31) : on les suspend.
                            .contextWrite(ctx -> ctx.put(TripNotifier.SILENT_PER_TRIP, true))
                            .map(list -> {
                                int created = (int) list.stream().filter(o -> "CREATED".equals(o.outcome())).count();
                                return new RepeatReport(created > 0 ? seriesId : null, list.size(), created,
                                        list.size() - created, list);
                            });
                })));
    }

    /** Équipier ajouté sur un trajet de la série (chauffeur, rôle, trajet). */
    @FunctionalInterface
    interface CrewAdded {
        void accept(UUID driverId, String role, UUID tripId);
    }

    /**
     * Récapitulatif unique : au chauffeur principal pour tous les trajets créés, à chaque chauffeur
     * équipier pour ceux où il a été ajouté. Un échec d'envoi ne change pas le rapport.
     */
    private Mono<Void> summarize(List<Occurrence> list, UUID driverId, Map<UUID, String> crewRoles,
                                 Map<UUID, List<UUID>> crewTrips, UUID actorId) {
        if (notifier == null) return Mono.empty();
        List<Occurrence> created = list.stream().filter(o -> "CREATED".equals(o.outcome())).toList();
        if (created.isEmpty()) return Mono.empty();
        Mono<Void> main = send(driverId, null, created, actorId);
        Mono<Void> crewMsgs = Flux.fromIterable(crewTrips.entrySet())
                .concatMap(e -> send(e.getKey(), TripCrewNotifier.roleLabel(crewRoles.get(e.getKey())),
                        created.stream().filter(o -> e.getValue().contains(o.tripId())).toList(), actorId))
                .then();
        return main.then(crewMsgs).onErrorResume(e -> {
            log.warn("[TRIP-REPEAT] récapitulatif non envoyé : {}", e.toString());
            return Mono.empty();
        });
    }

    private Mono<Void> send(UUID userId, String role, List<Occurrence> trips, UUID actorId) {
        if (trips.isEmpty()) return Mono.empty();
        return notifier.seriesAssigned(userId, actorId, role,
                trips.stream().map(o -> LocalDateTime.of(o.date(), o.startTime())).toList(),
                trips.stream().map(Occurrence::tripCode).toList(), trips.get(0).tripId());
    }

    private Mono<Occurrence> occurrence(Trip source, TripBlueprint bp, LocalDate date, LocalTime time, UUID actorId,
                                        LocalDateTime now, CrewAdded crewAdded) {
        LocalDateTime start = bp.slotStart(date, time);
        if (!start.isAfter(now)) {
            var e = TripRepeatException.dateInPast();
            return Mono.just(refused(start, e.getBusinessCode(), e.getMessage()));
        }
        var command = bp.toCommand(date, start.toLocalTime(), actorId, source.getFleetId(),
                source.getVehicleId(), source.getDriverId());
        return trips.createTrip(command)
                .flatMap(t -> copyCrew(bp, t.getId(), actorId, (d, r) -> crewAdded.accept(d, r, t.getId()))
                        .zipWith(copyTrailer(bp, t.getId(), actorId))
                        .map(z -> new Occurrence(start.toLocalDate(),
                        start.toLocalTime(), "CREATED", t.getId(), t.getTripCode(), null,
                        issues(z.getT1(), z.getT2()))))
                .onErrorResume(DomainException.class, e -> Mono.just(refused(start, e.getBusinessCode(), e.getMessage())))
                .onErrorResume(AccessDeniedException.class, e -> Mono.just(refused(start, "TRP_009", e.getMessage())))
                .onErrorResume(IllegalArgumentException.class, e -> Mono.just(refused(start, null, e.getMessage())))
                .onErrorResume(IllegalStateException.class, e -> Mono.just(refused(start, null, e.getMessage())))
                .onErrorResume(e -> {
                    log.warn("[TRIP-REPEAT] occurrence {} refusée : {}", start, e.toString());
                    return Mono.just(refused(start, null, "Erreur inattendue : trajet non créé."));
                })
                // Réponse vide de createTrip : jamais silencieuse dans le rapport.
                .defaultIfEmpty(refused(start, null, "Trajet non créé."));
    }

    /** Motif d'un trajet créé incomplet (équipage, remorque), nul s'il est complet. */
    private static String issues(List<String> crewIssues, List<String> trailerIssues) {
        List<String> parts = new java.util.ArrayList<>();
        if (!crewIssues.isEmpty()) parts.add("équipage incomplet. " + String.join(" ; ", crewIssues));
        if (!trailerIssues.isEmpty()) parts.add("remorque non attelée. " + String.join(" ; ", trailerIssues));
        return parts.isEmpty() ? null : "Trajet créé ; " + String.join(" ; ", parts);
    }

    private static Occurrence refused(LocalDateTime start, String code, String reason) {
        return new Occurrence(start.toLocalDate(), start.toLocalTime(), "REFUSED", null, null, code, reason);
    }

    private static Map<String, Object> ruleJson(RepeatCommand cmd, List<LocalDate> dates) {
        Map<String, Object> rule = new LinkedHashMap<>();
        if (cmd.rule() != null) {
            rule.put("rule", cmd.rule().name());
            if (cmd.daysOfWeek() != null) rule.put("daysOfWeek", cmd.daysOfWeek().stream().map(Enum::name).sorted().toList());
            rule.put("from", String.valueOf(cmd.from()));
            rule.put("until", String.valueOf(cmd.until()));
        }
        rule.put("dates", dates.stream().map(LocalDate::toString).toList());
        if (cmd.startTime() != null) rule.put("startTime", cmd.startTime().toString());
        return rule;
    }

    // ── Séries ───────────────────────────────────────────────────────────────

    public Mono<SeriesView> seriesOfTrip(UUID tripId, UUID actorId) {
        LocalDateTime now = LocalDateTime.now(clock);
        return trips.getTripById(tripId, actorId)
                .flatMap(trip -> store.seriesOfTrip(tripId)
                        .flatMap(seriesId -> store.findSeries(seriesId)
                                .flatMap(info -> store.seriesTrips(seriesId).collectList()
                                        .map(list -> new SeriesView(seriesId, info.sourceTripId(), list,
                                                (int) list.stream().filter(t -> isUpcoming(t, now)).count()))))
                        .defaultIfEmpty(new SeriesView(null, null, List.of(), 0)));
    }

    /** Annule les trajets encore planifiés et pas encore commencés de la série (motif obligatoire). */
    public Mono<CancelReport> cancelUpcoming(UUID seriesId, UUID actorId, String reason) {
        if (reason == null || reason.isBlank()) return Mono.error(TripRepeatException.reasonRequired());
        String motive = reason.trim();
        LocalDateTime now = LocalDateTime.now(clock);
        return store.findSeries(seriesId)
                .switchIfEmpty(Mono.error(TripRepeatException.seriesNotFound()))
                .flatMap(info -> accessScope.assertTripFleetAccess(actorId, info.fleetId()).thenReturn(info))
                .flatMap(info -> store.seriesTrips(seriesId)
                        .filter(t -> isUpcoming(t, now))
                        .concatMap(t -> trips.cancelTrip(t.id(), motive, actorId)
                                .map(c -> new CancelOutcome(t.id(), t.tripCode(), t.startDate(), "CANCELLED", null, null))
                                .onErrorResume(DomainException.class, e -> Mono.just(new CancelOutcome(t.id(), t.tripCode(),
                                        t.startDate(), "FAILED", e.getBusinessCode(), e.getMessage())))
                                .onErrorResume(e -> Mono.just(new CancelOutcome(t.id(), t.tripCode(), t.startDate(),
                                        "FAILED", null, e.getMessage()))))
                        .collectList()
                        .map(list -> {
                            int ok = (int) list.stream().filter(o -> "CANCELLED".equals(o.outcome())).count();
                            return new CancelReport(seriesId, ok, list.size() - ok, list);
                        }));
    }

    static boolean isUpcoming(TripRepeatStore.SeriesTrip t, LocalDateTime now) {
        if (!"SCHEDULED".equals(t.status()) || t.startDate() == null) return false;
        LocalDateTime start = LocalDateTime.of(t.startDate(), t.startTime() != null ? t.startTime() : LocalTime.MIDNIGHT);
        return start.isAfter(now);
    }

    // ── Modèles ──────────────────────────────────────────────────────────────

    public Flux<TemplateView> listTemplates(UUID actorId, UUID fleetId) {
        return accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId).flatMapMany(localId -> {
            Mono<List<UUID>> fleets = fleetId != null
                    ? accessScope.assertTripFleetAccess(actorId, fleetId).thenReturn(List.of(fleetId))
                    : store.visibleFleets(localId).collectList();
            return fleets.flatMapMany(store::listTemplates)
                    .concatMap(t -> store.managesFleet(localId, t.fleetId()).map(edit -> view(t, edit, null)));
        });
    }

    public Mono<TemplateView> getTemplate(UUID id, UUID actorId, LocalDate date, LocalTime time) {
        return readable(id, actorId).flatMap(t -> accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId)
                .flatMap(localId -> store.managesFleet(localId, t.fleetId()))
                .flatMap(edit -> check(actorId, t.fleetId(), t.content(), date, time)
                        .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                        .map(c -> view(t, edit, c.orElse(null)))));
    }

    public Mono<TemplateView> createFromTrip(UUID actorId, UUID tripId, String rawName) {
        String name = cleanName(rawName);
        if (name == null) return Mono.error(TripRepeatException.invalidName());
        return trips.getTripById(tripId, actorId).flatMap(trip -> blueprintOf(trip).flatMap(bp ->
                writer(actorId, trip.getFleetId()).flatMap(localId -> store.countActive(trip.getFleetId())
                        .flatMap(n -> n >= MAX_TEMPLATES_PER_FLEET
                                ? Mono.error(TripRepeatException.tooManyTemplates(MAX_TEMPLATES_PER_FLEET))
                                : store.nameTaken(trip.getFleetId(), name, null))
                        .flatMap(taken -> {
                            if (Boolean.TRUE.equals(taken)) return Mono.error(TripRepeatException.duplicateName());
                            UUID id = UUID.randomUUID();
                            return store.insertTemplate(id, trip.getFleetId(), name, bp, trip.getId(), localId)
                                    .then(store.findTemplate(id))
                                    .map(t -> view(t, true, null));
                        }))));
    }

    public Mono<TemplateView> rename(UUID id, UUID actorId, String rawName) {
        String name = cleanName(rawName);
        if (name == null) return Mono.error(TripRepeatException.invalidName());
        return readable(id, actorId).flatMap(t -> writer(actorId, t.fleetId())
                .then(store.nameTaken(t.fleetId(), name, id))
                .flatMap(taken -> Boolean.TRUE.equals(taken)
                        ? Mono.<TemplateView>error(TripRepeatException.duplicateName())
                        : store.renameTemplate(id, name).then(store.findTemplate(id)).map(r -> view(r, true, null))));
    }

    public Mono<Void> delete(UUID id, UUID actorId) {
        return readable(id, actorId).flatMap(t -> writer(actorId, t.fleetId()).then(store.deactivateTemplate(id)));
    }

    private Mono<TripRepeatStore.Template> readable(UUID id, UUID actorId) {
        return store.findTemplate(id)
                .switchIfEmpty(Mono.error(TripRepeatException.templateNotFound()))
                .flatMap(t -> accessScope.assertTripFleetAccess(actorId, t.fleetId()).thenReturn(t));
    }

    /** Écriture : gestionnaire de la flotte uniquement (l'admin de l'organisation lit). Renvoie l'id local. */
    private Mono<UUID> writer(UUID actorId, UUID fleetId) {
        return accessScope.assertTripFleetAccess(actorId, fleetId)
                .then(accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId))
                .flatMap(localId -> store.managesFleet(localId, fleetId)
                        .flatMap(ok -> Boolean.TRUE.equals(ok) ? Mono.just(localId)
                                : Mono.<UUID>error(TripRepeatException.managersOnly())));
    }

    static String cleanName(String raw) {
        if (raw == null) return null;
        String name = raw.trim().replaceAll("\\s+", " ");
        return name.isEmpty() || name.length() > MAX_NAME_LENGTH ? null : name;
    }

    private static TemplateView view(TripRepeatStore.Template t, boolean canEdit, ResourceCheck check) {
        return new TemplateView(t.id(), t.fleetId(), t.fleetName(), t.name(), t.content(), t.sourceTripId(),
                t.createdAt(), t.updatedAt(), canEdit, check);
    }
}
