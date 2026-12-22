package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.TripReturnDeclarationStore.CorrectedValues;
import com.yowyob.fleet.application.service.TripReturnDeclarationStore.Declaration;
import com.yowyob.fleet.application.service.TripReturnDeclarationStore.DetailReturn;
import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder;
import com.yowyob.fleet.domain.exception.TripClosureException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.TripReturnRules;
import com.yowyob.fleet.domain.model.TripReturnRules.Signal;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.TripPositionPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripDetailEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FuelRechargeR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.OperationalParameterR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripDetailR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Clôture du trajet en deux temps.
 *
 * <p>1. Le chauffeur déclare son retour (trajet DEPARTED ou ARRIVED → RETURN_DECLARED) : heure (saisie hors
 * ligne bornée entre le départ et maintenant), lieu et GPS, index km (au moins l'index de départ et le dernier
 * relevé), carburant (au plus le réservoir, même règle de consommation que le retour enregistré par le
 * gestionnaire), photo du tableau de bord obligatoire, quantités rapportées, remarques. Le véhicule (sauf
 * immobilisé) et le chauffeur sont libérés, l'odomètre prend l'index déclaré, les arrêts encore ouverts sont
 * passés. Distance et consommation ne sont reportées sur le trajet qu'à la validation : les statistiques ne
 * comptent que les trajets COMPLETED.
 *
 * <p>2. Le gestionnaire valide tel quel, corrige puis valide (motif obligatoire, valeurs déclarées gardées), ou
 * demande une correction (motif ; le trajet reste RETURN_DECLARED et le chauffeur redéclare).
 */
@Service
@RequiredArgsConstructor
public class TripClosureService {

    /** Le tracé GPS garde au plus ce nombre de points par trajet (migration 072). */
    static final int GPS_TRACK_LIMIT = 200;
    static final String MANAGER_RETURN_REASON = "Retour enregistré par le gestionnaire.";

    private final TripR2dbcRepository trips;

    /** Attelage (085) : la remorque est libérée avec le véhicule ; absent des tests unitaires. */
    private TripCouplingService coupling;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCoupling(TripCouplingService coupling) {
        this.coupling = coupling;
    }
    private final TripDetailR2dbcRepository details;
    private final VehicleLocalR2dbcRepository vehicles;
    private final OperationalParameterR2dbcRepository operational;
    private final FuelRechargeR2dbcRepository fuelRecharges;
    private final DriverPersistencePort drivers;
    private final TripPositionPersistencePort positions;
    private final TripStopService stops;
    private final AccessScopeService accessScope;
    private final TripReturnDeclarationStore store;
    private final TripClosureNotifier notifier;
    private final IntegrationEventRecorder events;
    private final DatabaseClient db;

    // ── Commandes et vues ─────────────────────────────────────────────────────

    public record DeclareCommand(LocalDateTime returnedAt, String returnLocation, BigDecimal returnLat,
                                 BigDecimal returnLng, BigDecimal returnKmIndex, BigDecimal returnFuelIndex,
                                 String dashboardPhotoUrl, String notes, List<DetailReturn> detailReturns) {}

    /** Valeurs corrigées par le gestionnaire ; un champ nul garde la valeur déclarée. */
    public record Corrections(LocalDateTime returnedAt, String returnLocation, BigDecimal returnKmIndex,
                              BigDecimal returnFuelIndex, List<DetailReturn> detailReturns) {}

    /**
     * État de la clôture d'un trajet : déclaration courante (la plus récente), historique, relevés de
     * départ et carburant rechargé pendant le trajet, pour recalculer distance et consommation.
     */
    public record ClosureView(UUID tripId, String tripCode, String tripStatus, BigDecimal departureKmIndex,
                              BigDecimal departureFuelIndex, LocalDateTime departedAt, BigDecimal tankCapacity,
                              BigDecimal averageFuelConsumption, BigDecimal refueledLiters,
                              BigDecimal consumptionPer100, boolean awaitingValidation, boolean correctionRequested,
                              Declaration current, List<Declaration> history) {}

    // ── 1. Déclaration du chauffeur ──────────────────────────────────────────

    @Transactional
    public Mono<ClosureView> declare(UUID tripId, DeclareCommand cmd, UUID actorId) {
        return accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId)
            .flatMap(localId -> trips.findById(tripId)
                .switchIfEmpty(Mono.error(TripException.notFound(tripId)))
                .flatMap(trip -> {
                    if (!localId.equals(trip.getDriverId())) {
                        return Mono.error(TripClosureException.notTripDriver());
                    }
                    boolean first = isInProgress(trip.getStatus());
                    if (!first && !"RETURN_DECLARED".equals(trip.getStatus())) {
                        return Mono.error(TripClosureException.notDeclarable());
                    }
                    if (cmd.dashboardPhotoUrl() == null || cmd.dashboardPhotoUrl().isBlank()) {
                        return Mono.error(TripClosureException.dashboardPhotoRequired());
                    }
                    if (cmd.returnKmIndex() == null || cmd.returnFuelIndex() == null) {
                        return Mono.error(TripClosureException.readingsRequired());
                    }
                    // Redéclaration : seulement après une demande de correction du gestionnaire.
                    Mono<Void> notPending = first ? Mono.empty()
                        : store.findPending(tripId).flatMap(p -> Mono.<Void>error(TripClosureException.alreadyDeclared()));
                    return notPending.then(Mono.defer(() -> declare(trip, cmd, localId, first)));
                }));
    }

    private Mono<ClosureView> declare(TripEntity trip, DeclareCommand cmd, UUID driverId, boolean first) {
        LocalDateTime now = LocalDateTime.now().withNano(0);
        LocalDateTime departedAt = departedAt(trip);
        LocalDateTime returnedAt = TripReturnRules.boundReturnedAt(cmd.returnedAt(), departedAt, now);
        // Pleins comptés jusqu'à la première déclaration : le véhicule, libéré depuis, a pu repartir.
        Mono<BigDecimal> refueled = store.findByTrip(trip.getId()).map(Declaration::declaredAt).reduce((a, b) -> b)
            .defaultIfEmpty(now)
            .flatMap(until -> refueled(trip, until));
        return Mono.zip(
                vehicles.findById(trip.getVehicleId()).defaultIfEmpty(new VehicleLocalEntity()),
                currentOdometer(trip.getVehicleId()),
                refueled,
                positions.track(trip.getId(), GPS_TRACK_LIMIT).collectList(),
                store.findByTrip(trip.getId()).collectList())
            .flatMap(t -> {
                VehicleLocalEntity vehicle = t.getT1();
                BigDecimal odometer = t.getT2();
                List<Declaration> previous = t.getT5();
                Declaration last = previous.isEmpty() ? null : previous.get(0);
                BigDecimal consumed;
                try {
                    // Redéclaration : le compteur porte déjà l'index de la déclaration précédente (ou d'un
                    // trajet suivant) ; seul l'index de départ borne alors la correction.
                    TripReturnRules.checkKm(cmd.returnKmIndex(), trip.getDepartureKmIndex(), first ? odometer : null);
                    TripReturnRules.checkFuelTank(cmd.returnFuelIndex(), vehicle.getTankCapacity());
                    consumed = TripService.computeFuelConsumed(trip.getDepartureFuelIndex(), t.getT3(), cmd.returnFuelIndex());
                } catch (RuntimeException e) {
                    return Mono.error(e);
                }
                BigDecimal distance = TripReturnRules.distance(cmd.returnKmIndex(), trip.getDepartureKmIndex());
                Double gps = TripReturnRules.gpsDistanceKm(t.getT4());
                List<Signal> signals = TripReturnRules.signals(distance, gps, t.getT4().size() >= GPS_TRACK_LIMIT,
                    consumed, vehicle.getAverageFuelConsumption());
                List<DetailReturn> returns = cmd.detailReturns() != null ? cmd.detailReturns() : List.of();
                Declaration declaration = new Declaration(UUID.randomUUID(), trip.getId(),
                    last != null ? last.version() + 1 : 1, driverId, now, returnedAt, clean(cmd.returnLocation()),
                    cmd.returnLat(), cmd.returnLng(), cmd.returnKmIndex(), cmd.returnFuelIndex(),
                    cmd.dashboardPhotoUrl().trim(), clean(cmd.notes()), returns, distance, consumed,
                    gps != null ? BigDecimal.valueOf(gps).setScale(2, RoundingMode.HALF_UP) : null, signals,
                    TripReturnDeclarationStore.PENDING, null, null, null, null, null);
                BigDecimal previousKm = last != null ? last.returnKmIndex() : null;
                String statusBefore = trip.getStatus();

                trip.setStatus("RETURN_DECLARED");
                applyReturn(trip, returnedAt, declaration.returnLocation(), cmd.returnLat(), cmd.returnLng(),
                    cmd.returnKmIndex(), cmd.returnFuelIndex());
                boolean linked = trip.isDriverVehicleLinked();
                trip.setDriverVehicleLinked(false);
                trip.setNew(false);

                Mono<Void> release = first
                    ? stops.closeRemaining(trip.getId())
                        .then(releaseVehicle(trip.getVehicleId(), trip.getId()))
                        .then(coupling != null ? coupling.released(trip) : Mono.<Void>empty())
                        .then(linked ? unlink(trip.getDriverId(), trip.getVehicleId()) : Mono.<Void>empty())
                    : Mono.empty();
                return applyDetailReturns(trip.getId(), returns)
                    .then(release)
                    .then(moveOdometer(trip.getVehicleId(), previousKm, cmd.returnKmIndex()))
                    .then(store.insert(declaration))
                    .then(Mono.defer(() -> trips.save(trip)))
                    .flatMap(saved -> (first
                            ? events.missionStatusChanged(saved.getId(), statusBefore, "RETURN_DECLARED", null)
                            : Mono.<Void>empty())
                        .then(notifier.declared(saved, distance, signals, !first, driverId))
                        .then(view(saved)));
            });
    }

    // ── 2. Décision du gestionnaire ──────────────────────────────────────────

    /** Valide le retour déclaré, tel quel ({@code corrections} nul) ou corrigé (motif obligatoire). */
    @Transactional
    public Mono<ClosureView> validate(UUID tripId, Corrections corrections, String reason, UUID managerId) {
        return pendingForManager(tripId, managerId).flatMap(ctx -> {
            TripEntity trip = ctx.trip();
            Declaration declared = ctx.declaration();
            boolean corrected = corrections != null;
            String why = clean(reason);
            if (corrected && why == null) {
                return Mono.error(TripClosureException.reasonRequired());
            }
            LocalDateTime now = LocalDateTime.now().withNano(0);
            LocalDateTime returnedAt = corrected && corrections.returnedAt() != null ? corrections.returnedAt() : declared.returnedAt();
            String location = corrected && clean(corrections.returnLocation()) != null
                ? clean(corrections.returnLocation()) : declared.returnLocation();
            BigDecimal km = corrected && corrections.returnKmIndex() != null ? corrections.returnKmIndex() : declared.returnKmIndex();
            BigDecimal fuel = corrected && corrections.returnFuelIndex() != null ? corrections.returnFuelIndex() : declared.returnFuelIndex();
            List<DetailReturn> returns = mergeReturns(declared.detailReturns(),
                corrected ? corrections.detailReturns() : null);
            if (corrected && returnedAt.equals(declared.returnedAt()) && Objects.equals(location, declared.returnLocation())
                    && km.compareTo(declared.returnKmIndex()) == 0 && fuel.compareTo(declared.returnFuelIndex()) == 0
                    && returns.equals(declared.detailReturns())) {
                return Mono.error(TripClosureException.nothingCorrected());
            }
            // Les pleins comptés sont ceux faits jusqu'à la déclaration : le véhicule, libéré depuis,
            // a pu repartir et être rechargé pour un autre trajet.
            return Mono.zip(
                    vehicles.findById(trip.getVehicleId()).defaultIfEmpty(new VehicleLocalEntity()),
                    refueled(trip, declared.declaredAt()))
                .flatMap(t -> {
                    BigDecimal consumed;
                    try {
                        if (corrected) {
                            TripReturnRules.checkCorrectedReturnedAt(returnedAt, departedAt(trip), now);
                            TripReturnRules.checkKm(km, trip.getDepartureKmIndex(), null);
                            TripReturnRules.checkFuelTank(fuel, t.getT1().getTankCapacity());
                        }
                        consumed = TripService.computeFuelConsumed(trip.getDepartureFuelIndex(), t.getT2(), fuel);
                    } catch (RuntimeException e) {
                        return Mono.error(e);
                    }
                    BigDecimal distance = TripReturnRules.distance(km, trip.getDepartureKmIndex());
                    CorrectedValues values = corrected
                        ? new CorrectedValues(returnedAt, location, km, fuel, distance, consumed, returns) : null;

                    trip.setStatus("COMPLETED");
                    applyReturn(trip, returnedAt, location, trip.getReturnLat(), trip.getReturnLng(), km, fuel);
                    trip.setComputedDistanceKm(distance);
                    trip.setComputedFuelConsumed(consumed);
                    trip.setDistanceKm(distance != null ? distance.doubleValue() : null);
                    LocalDateTime departed = departedAt(trip);
                    trip.setDurationMinutes(departed != null ? (int) ChronoUnit.MINUTES.between(departed, returnedAt) : null);
                    trip.setReturnRegisteredAt(Instant.now());
                    trip.setNew(false);

                    return store.review(declared.id(), corrected ? TripReturnDeclarationStore.CORRECTED
                                : TripReturnDeclarationStore.VALIDATED, managerId, why, values, now)
                        .flatMap(n -> n > 0 ? Mono.<Void>empty() : Mono.<Void>error(TripClosureException.noPendingDeclaration()))
                        .then(corrected ? applyDetailReturns(trip.getId(), returns) : Mono.<Void>empty())
                        .then(corrected ? moveOdometer(trip.getVehicleId(), declared.returnKmIndex(), km) : Mono.<Void>empty())
                        .then(Mono.defer(() -> trips.save(trip)))
                        .flatMap(saved -> refreshShiftKm(saved.getAssignmentId())
                            .then(events.missionStatusChanged(saved.getId(), "RETURN_DECLARED", "COMPLETED", null))
                            .then(notifier.validated(saved, corrected, why, managerId))
                            .then(view(saved)));
                });
        });
    }

    /** Demande au chauffeur de corriger sa déclaration (motif obligatoire) ; le trajet reste RETURN_DECLARED. */
    @Transactional
    public Mono<ClosureView> requestCorrection(UUID tripId, String reason, UUID managerId) {
        String why = clean(reason);
        if (why == null) {
            return Mono.error(TripClosureException.reasonRequired());
        }
        return pendingForManager(tripId, managerId).flatMap(ctx ->
            store.review(ctx.declaration().id(), TripReturnDeclarationStore.CORRECTION_REQUESTED, managerId, why, null,
                    LocalDateTime.now().withNano(0))
                .flatMap(n -> n > 0 ? Mono.<Void>empty() : Mono.<Void>error(TripClosureException.noPendingDeclaration()))
                .then(notifier.correctionRequested(ctx.trip(), why, managerId))
                .then(view(ctx.trip())));
    }

    /** État de la clôture : chauffeur du trajet ou gestionnaire de sa flotte. */
    public Mono<ClosureView> get(UUID tripId, UUID actorId) {
        return trips.findById(tripId)
            .switchIfEmpty(Mono.error(TripException.notFound(tripId)))
            .flatMap(trip -> accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId)
                .flatMap(localId -> localId.equals(trip.getDriverId())
                    ? Mono.<Void>empty()
                    : accessScope.assertTripFleetAccess(actorId, trip.getFleetId()))
                .then(Mono.defer(() -> view(trip))));
    }

    /**
     * Retour enregistré directement par le gestionnaire (/trips/return) sur un retour déclaré : la
     * déclaration en attente est close comme corrigée (ses valeurs restent l'historique).
     */
    public Mono<Void> closedByManagerReturn(UUID tripId, UUID managerId) {
        return store.findPending(tripId)
            .flatMap(d -> store.review(d.id(), TripReturnDeclarationStore.CORRECTED, managerId, MANAGER_RETURN_REASON,
                null, LocalDateTime.now().withNano(0)))
            .then();
    }

    /** Rappel au gestionnaire : retours déclarés non validés depuis 24 h (une fois par trajet). */
    public Mono<Long> remindPendingValidations(LocalDateTime now) {
        return store.claimReminders(now.minusHours(24), now)
            .concatMap(tripId -> trips.findById(tripId).flatMap(trip -> notifier.reminder(trip).thenReturn(tripId)))
            .count();
    }

    // ── Interne ───────────────────────────────────────────────────────────────

    private record Pending(TripEntity trip, Declaration declaration) {}

    private Mono<Pending> pendingForManager(UUID tripId, UUID managerId) {
        return trips.findById(tripId)
            .switchIfEmpty(Mono.error(TripException.notFound(tripId)))
            .flatMap(trip -> accessScope.assertTripFleetAccess(managerId, trip.getFleetId())
                .then(Mono.defer(() -> "RETURN_DECLARED".equals(trip.getStatus())
                    ? store.findPending(tripId)
                    : Mono.<Declaration>empty()))
                .switchIfEmpty(Mono.error(TripClosureException.noPendingDeclaration()))
                .map(d -> new Pending(trip, d)));
    }

    private Mono<ClosureView> view(TripEntity trip) {
        LocalDateTime departed = departedAt(trip);
        return Mono.zip(
                store.findByTrip(trip.getId()).collectList(),
                vehicles.findById(trip.getVehicleId()).defaultIfEmpty(new VehicleLocalEntity()))
            .flatMap(t -> {
                List<Declaration> history = t.getT1();
                Declaration current = history.isEmpty() ? null : history.get(0);
                LocalDateTime until = current != null ? current.declaredAt() : LocalDateTime.now();
                return refueled(trip, until).map(refueled -> {
                    BigDecimal distance = current == null ? null
                        : (current.correctedValues() != null ? current.correctedValues().computedDistanceKm() : current.computedDistanceKm());
                    BigDecimal consumed = current == null ? null
                        : (current.correctedValues() != null ? current.correctedValues().computedFuelConsumed() : current.computedFuelConsumed());
                    boolean pending = current != null && TripReturnDeclarationStore.PENDING.equals(current.status());
                    boolean correction = current != null && TripReturnDeclarationStore.CORRECTION_REQUESTED.equals(current.status());
                    return new ClosureView(trip.getId(), trip.getTripCode(), trip.getStatus(), trip.getDepartureKmIndex(),
                        trip.getDepartureFuelIndex(), departed, t.getT2().getTankCapacity(),
                        t.getT2().getAverageFuelConsumption(), refueled, TripReturnRules.ratePer100(distance, consumed),
                        pending, correction, current, history);
                });
            });
    }

    private static void applyReturn(TripEntity trip, LocalDateTime returnedAt, String location, BigDecimal lat,
                                    BigDecimal lng, BigDecimal km, BigDecimal fuel) {
        trip.setEndDate(returnedAt.toLocalDate());
        trip.setEndTime(returnedAt.toLocalTime());
        trip.setReturnLocation(location);
        trip.setReturnLat(lat);
        trip.setReturnLng(lng);
        trip.setReturnKmIndex(km);
        trip.setReturnFuelIndex(fuel);
    }

    /** Quantités rapportées : lignes de CE trajet, entre 0 et la quantité chargée. */
    private Mono<Void> applyDetailReturns(UUID tripId, List<DetailReturn> returns) {
        if (returns == null || returns.isEmpty()) return Mono.empty();
        return Flux.fromIterable(returns)
            .concatMap(r -> (r.detailId() == null ? Mono.<TripDetailEntity>empty() : details.findById(r.detailId()))
                .filter(d -> tripId.equals(d.getTripId()))
                .switchIfEmpty(Mono.error(TripClosureException.detailNotInTrip()))
                .flatMap(d -> {
                    int loaded = d.getDepartureQuantity() != null ? d.getDepartureQuantity() : d.getQuantity();
                    Integer qty = r.returnQuantity();
                    if (qty == null || qty < 0 || qty > loaded) {
                        return Mono.error(TripClosureException.invalidReturnQuantity(loaded));
                    }
                    d.setReturnQuantity(qty);
                    d.setNew(false);
                    return details.save(d);
                }))
            .then();
    }

    /** Lignes corrigées par-dessus les lignes déclarées (même ordre, nouvelles lignes ajoutées). */
    static List<DetailReturn> mergeReturns(List<DetailReturn> declared, List<DetailReturn> corrections) {
        List<DetailReturn> base = declared != null ? declared : List.of();
        if (corrections == null || corrections.isEmpty()) return base;
        Map<UUID, DetailReturn> byId = corrections.stream().filter(c -> c.detailId() != null)
            .collect(Collectors.toMap(DetailReturn::detailId, Function.identity(), (a, b) -> b, java.util.LinkedHashMap::new));
        List<DetailReturn> out = new java.util.ArrayList<>();
        for (DetailReturn d : base) {
            DetailReturn c = byId.remove(d.detailId());
            out.add(c != null ? c : d);
        }
        out.addAll(byId.values());
        return out;
    }

    /**
     * Odomètre : l'index déclaré s'il dépasse le relevé ; s'il remplace un index précédent de ce trajet
     * resté le dernier relevé du véhicule, il le remplace même à la baisse.
     */
    private Mono<Void> moveOdometer(UUID vehicleId, BigDecimal previousKm, BigDecimal km) {
        if (km == null) return Mono.empty();
        return operational.findByVehicleId(vehicleId)
            .flatMap(op -> {
                BigDecimal cur = op.getOdometerReading() != null ? op.getOdometerReading() : BigDecimal.ZERO;
                boolean ownReading = previousKm != null && cur.compareTo(previousKm) == 0;
                BigDecimal next = ownReading ? km : km.max(cur);
                if (next.compareTo(cur) == 0) return Mono.empty();
                op.setOdometerReading(next);
                op.setMileage(next);
                return operational.save(op);
            })
            .then();
    }

    /** Le véhicule ON_TRIP redevient disponible si aucun autre trajet ne le mobilise (jamais s'il est immobilisé). */
    private Mono<Void> releaseVehicle(UUID vehicleId, UUID tripId) {
        return trips.existsInProgressTripForVehicle(vehicleId, tripId)
            .filter(busy -> !Boolean.TRUE.equals(busy))
            .flatMap(free -> vehicles.findById(vehicleId))
            .filter(v -> "ON_TRIP".equals(v.getStatus()))
            .flatMap(v -> {
                v.setStatus("AVAILABLE");
                v.setNew(false);
                return vehicles.save(v)
                    .then(events.vehicleStatusChanged(vehicleId, "ON_TRIP", "AVAILABLE", "mission:" + tripId));
            })
            .then();
    }

    /** Défait la liaison chauffeur ↔ véhicule posée par ce trajet à son départ. */
    private Mono<Void> unlink(UUID driverId, UUID vehicleId) {
        Mono<Void> driver = drivers.findById(driverId)
            .flatMap(d -> vehicleId.equals(d.assignedVehicleId())
                ? drivers.updateVehicleAssignment(driverId, null)
                : Mono.<Void>empty());
        Mono<Void> vehicle = vehicles.findById(vehicleId)
            .filter(v -> driverId.equals(v.getCurrentDriverId()))
            .flatMap(v -> {
                v.setCurrentDriverId(null);
                v.setNew(false);
                return vehicles.save(v);
            })
            .then();
        return driver.then(vehicle);
    }

    /** Poste déjà clos automatiquement : ses km sont recalculés avec ce trajet désormais terminé. */
    private Mono<Void> refreshShiftKm(UUID assignmentId) {
        if (assignmentId == null) return Mono.empty();
        return db.sql("""
                UPDATE fleet.assignments a
                SET actual_km = (SELECT COALESCE(SUM(COALESCE(t.computed_distance_km, t.distance_km, 0)), 0)
                                 FROM fleet.trips t
                                 WHERE t.assignment_id = a.id AND t.status = 'COMPLETED' AND t.deleted_at IS NULL)
                WHERE a.id = :id AND a.status = 'COMPLETED'
                """)
            .bind("id", assignmentId)
            .fetch().rowsUpdated().then();
    }

    private Mono<BigDecimal> currentOdometer(UUID vehicleId) {
        return operational.findByVehicleId(vehicleId)
            .map(op -> op.getOdometerReading() != null ? op.getOdometerReading() : BigDecimal.ZERO)
            .defaultIfEmpty(BigDecimal.ZERO);
    }

    /** Litres rechargés sur le véhicule entre le départ réel et {@code until}. */
    private Mono<BigDecimal> refueled(TripEntity trip, LocalDateTime until) {
        LocalDateTime departed = departedAt(trip);
        if (departed == null || trip.getDepartureFuelIndex() == null) return Mono.just(BigDecimal.ZERO);
        return fuelRecharges.sumQuantityByVehicleAndPeriod(trip.getVehicleId(), departed, until.plusSeconds(1))
            .defaultIfEmpty(BigDecimal.ZERO);
    }

    private static LocalDateTime departedAt(TripEntity trip) {
        return trip.getStartDate() != null
            ? ResourceAvailabilityService.slotStart(trip.getStartDate(), trip.getStartTime()) : null;
    }

    private static boolean isInProgress(String status) {
        return "DEPARTED".equals(status) || "ARRIVED".equals(status);
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
