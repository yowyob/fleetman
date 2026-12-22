package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.PlanningException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.Assignment;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.ports.out.AssignmentPersistencePort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.ResourceLockPort;
import com.yowyob.fleet.domain.exception.DriverException;
import com.yowyob.fleet.domain.model.DocumentCatalog;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DocumentEntity;
import com.yowyob.fleet.domain.model.DrivingLicenseRules;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleTypeEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleTypeR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.UUID;
import org.springframework.r2dbc.core.DatabaseClient;
import java.util.function.Supplier;

/**
 * Disponibilité des véhicules et des chauffeurs par CRÉNEAU HORAIRE
 * (GESTION_TRAJETS_ALLERS_RETOURS.md §6.5).
 *
 * Deux créneaux sont en conflit s'ils se chevauchent (début1 &lt; fin2 ET fin1 &gt; début2)
 * pour le même véhicule ou le même chauffeur. Règle commune aux trajets et aux affectations :
 * <ul>
 *   <li>trajet ↔ trajet : même véhicule ou même chauffeur ;</li>
 *   <li>affectation ↔ affectation : même véhicule ou même chauffeur ;</li>
 *   <li>trajet ↔ affectation : véhicule affecté à un AUTRE chauffeur, ou chauffeur affecté
 *       à un AUTRE véhicule. Un trajet du même binôme s'inscrit dans le cadre de son
 *       affectation (§7.1 : « une affectation peut servir de cadre à plusieurs trajets »).</li>
 * </ul>
 * Les vérifications verrouillent d'abord les ressources ({@link ResourceLockPort}) : elles
 * doivent être appelées dans une transaction qui inclut l'écriture de l'engagement.
 */
@Service
@RequiredArgsConstructor
public class ResourceAvailabilityService {

    /** Fin d'un créneau dont le retour n'est pas planifié (créneau ouvert). */
    public static final LocalDateTime OPEN_END = LocalDateTime.of(9999, 12, 31, 23, 59, 59);

    private final TripR2dbcRepository tripRepository;
    private final AssignmentPersistencePort assignmentPort;
    private final AccessScopeService accessScope;
    private final ResourceLockPort resourceLock;
    private final DocumentComplianceService documentCompliance;
    private final VehicleLocalR2dbcRepository vehicleRepository;
    private final VehicleTypeR2dbcRepository vehicleTypeRepository;
    private final com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverAbsenceR2dbcRepository absenceRepository;
    private final org.springframework.r2dbc.core.DatabaseClient db;

    public static LocalDateTime slotStart(LocalDate date, LocalTime time) {
        return LocalDateTime.of(date, time != null ? time : LocalTime.MIDNIGHT);
    }

    public static LocalDateTime slotEnd(LocalDateTime scheduledReturn) {
        return scheduledReturn != null ? scheduledReturn : OPEN_END;
    }

    // ── Créneaux ─────────────────────────────────────────────────────────────

    /** Le binôme véhicule/chauffeur peut-il être engagé sur ce créneau de trajet ? */
    public Mono<Void> assertTripSlotFree(UUID vehicleId, UUID driverId,
                                         LocalDateTime start, LocalDateTime end,
                                         UUID excludeTripId) {
        LocalDateTime now = LocalDateTime.now();
        // Verrou véhicule + chauffeur jusqu'à la fin de la transaction appelante : une demande
        // concurrente sur l'une de ces ressources attend, puis voit l'engagement déjà pris.
        Mono<Void> lock = resourceLock.lock(vehicleId, driverId);
        Mono<Void> vehicleTrips = tripRepository
                .existsOverlappingTripForVehicle(vehicleId, start, end, now, excludeTripId)
                .flatMap(busy -> fail(busy, TripException::vehicleSlotConflict));
        Mono<Void> driverTrips = tripRepository
                .existsOverlappingTripForDriver(driverId, start, end, now, excludeTripId)
                .flatMap(busy -> fail(busy, TripException::driverSlotConflict));
        Mono<Void> vehicleAssignments = assignmentPort
                .findConflictingByVehicle(vehicleId, start, end, null)
                .filter(a -> !a.getDriverId().equals(driverId))
                .hasElements()
                .flatMap(busy -> fail(busy, TripException::vehicleSlotConflict));
        Mono<Void> driverAssignments = assignmentPort
                .findConflictingByDriver(driverId, start, end, null)
                .filter(a -> !a.getVehicleId().equals(vehicleId))
                .hasElements()
                .flatMap(busy -> fail(busy, TripException::driverSlotConflict));
        // Équipage (084) : un chauffeur équipier d'un autre trajet est occupé comme un chauffeur principal.
        Mono<Void> driverCrew = driverIsCrewOnOverlappingTrip(driverId, start, end, excludeTripId)
                .flatMap(busy -> fail(busy, TripException::driverSlotConflict));
        return lock.then(vehicleTrips).then(driverTrips).then(driverCrew).then(vehicleAssignments).then(driverAssignments);
    }

    /**
     * Le chauffeur est-il équipier (second chauffeur ou assistant) d'un trajet non terminé qui chevauche
     * le créneau ? Même définition du créneau que pour le chauffeur principal (TripR2dbcRepository).
     */
    public Mono<Boolean> driverIsCrewOnOverlappingTrip(UUID driverId, LocalDateTime start, LocalDateTime end,
                                                       UUID excludeTripId) {
        if (db == null || driverId == null) return Mono.just(false);
        DatabaseClient.GenericExecuteSpec spec = db.sql("SELECT EXISTS (SELECT 1 FROM fleet.trip_crew c "
                        + "JOIN fleet.trips t ON t.id = c.trip_id "
                        + "WHERE c.driver_id = :driverId AND c.removed_at IS NULL AND " + TripR2dbcRepository.OPEN_TRIP
                        + "AND " + TripR2dbcRepository.SLOT_START + " < :slotEnd AND " + TripR2dbcRepository.SLOT_END
                        + " > :slotStart) AS busy")
                .bind("driverId", driverId)
                .bind("slotStart", start)
                .bind("slotEnd", end)
                .bind("now", LocalDateTime.now());
        spec = excludeTripId != null ? spec.bind("excludeTripId", excludeTripId) : spec.bindNull("excludeTripId", UUID.class);
        return spec.map((row, meta) -> Boolean.TRUE.equals(row.get("busy", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    /** Le chauffeur est-il équipier d'un trajet non terminé (planifié ou en cours) ? */
    public Mono<Boolean> driverHasOpenCrewTrip(UUID driverId) {
        if (db == null || driverId == null) return Mono.just(false);
        return db.sql("SELECT EXISTS (SELECT 1 FROM fleet.trip_crew c JOIN fleet.trips t ON t.id = c.trip_id "
                        + "WHERE c.driver_id = :driverId AND c.removed_at IS NULL AND t.deleted_at IS NULL "
                        + "AND t.status IN ('SCHEDULED', 'DEPARTED', 'ARRIVED')) AS busy")
                .bind("driverId", driverId)
                .map((row, meta) -> Boolean.TRUE.equals(row.get("busy", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    /** Le binôme véhicule/chauffeur peut-il être affecté sur ce créneau ? */
    public Mono<Void> assertAssignmentSlotFree(UUID vehicleId, UUID driverId,
                                               LocalDateTime start, LocalDateTime end,
                                               UUID excludeAssignmentId) {
        Mono<Void> lock = resourceLock.lock(vehicleId, driverId);
        Mono<Void> vehicleAssignments = assignmentPort
                .findConflictingByVehicle(vehicleId, start, end, excludeAssignmentId)
                .next()
                .flatMap(a -> Mono.zip(vehicleLabel(vehicleId), driverLabel(a.getDriverId()))
                        .flatMap(l -> Mono.<Void>error(PlanningException.vehicleConflict(
                                l.getT1(), "un poste", l.getT2(), a.getStartDatetime(), a.getEndDatetime()))));
        Mono<Void> driverAssignments = assignmentPort
                .findConflictingByDriver(driverId, start, end, excludeAssignmentId)
                .next()
                .flatMap(a -> Mono.zip(driverLabel(driverId), vehicleLabel(a.getVehicleId()))
                        .flatMap(l -> Mono.<Void>error(PlanningException.driverConflict(
                                l.getT1(), "un poste", l.getT2(), a.getStartDatetime(), a.getEndDatetime()))));
        Mono<Void> crossTrips = tripRepository
                .findOverlappingTripsForResources(vehicleId, driverId, start, end, LocalDateTime.now(), null)
                .concatMap(trip -> {
                    LocalDateTime tripStart = trip.getStartDate() == null ? null
                            : trip.getStartDate().atTime(trip.getStartTime() != null ? trip.getStartTime() : LocalTime.MIDNIGHT);
                    if (vehicleId.equals(trip.getVehicleId()) && !driverId.equals(trip.getDriverId())) {
                        return Mono.zip(vehicleLabel(vehicleId), driverLabel(trip.getDriverId()))
                                .flatMap(l -> Mono.<Void>error(PlanningException.vehicleConflict(
                                        l.getT1(), "un trajet", l.getT2(), tripStart, trip.getScheduledReturnDatetime())));
                    }
                    if (driverId.equals(trip.getDriverId()) && !vehicleId.equals(trip.getVehicleId())) {
                        return Mono.zip(driverLabel(driverId), vehicleLabel(trip.getVehicleId()))
                                .flatMap(l -> Mono.<Void>error(PlanningException.driverConflict(
                                        l.getT1(), "un trajet", l.getT2(), tripStart, trip.getScheduledReturnDatetime())));
                    }
                    return Mono.<Void>empty();
                })
                .then();
        // Équipage (084) : un chauffeur équipier d'un trajet sur ce créneau ne peut pas prendre un poste.
        Mono<Void> crewTrips = driverIsCrewOnOverlappingTrip(driverId, start, end, null)
                .flatMap(busy -> Boolean.TRUE.equals(busy)
                        ? driverLabel(driverId).flatMap(name -> Mono.<Void>error(PlanningException.driverConflict(
                                name, "une place d'équipier sur un trajet", null, start, end)))
                        : Mono.<Void>empty());
        return lock.then(vehicleAssignments).then(driverAssignments).then(crossTrips).then(crewTrips);
    }

    // ── Flotte opérationnelle ────────────────────────────────────────────────

    /**
     * Une flotte dont le gestionnaire est suspendu (ou clôturé) est gelée : aucun nouveau trajet,
     * départ ni affectation tant que l'administrateur ne l'a pas réactivé ou n'a pas transféré la
     * flotte. Les trajets déjà partis peuvent se terminer (retour non concerné).
     */
    public Mono<Void> assertFleetOperable(UUID fleetId) {
        if (fleetId == null) {
            return Mono.empty();
        }
        return db.sql("""
                        SELECT f.name, fm.account_status
                        FROM fleet.fleets f LEFT JOIN fleet.fleet_managers fm ON fm.user_id = f.manager_id
                        WHERE f.id = :f
                        """)
                .bind("f", fleetId)
                .fetch().one()
                .flatMap(row -> {
                    Object status = row.get("account_status");
                    return status == null || "ACTIVE".equals(status.toString())
                            ? Mono.<Void>empty()
                            : Mono.<Void>error(com.yowyob.fleet.domain.exception.FleetException.frozen(
                                    String.valueOf(row.get("name"))));
                });
    }

    // ── Équipage qualifié ────────────────────────────────────────────────────

    /**
     * Le binôme peut-il partir sur ce créneau ? Chauffeur présent (ni congé, ni arrêt, ni
     * suspension sur ces jours), permis valide couvrant la catégorie du véhicule, et véhicule
     * en règle (assurance, visite technique, carte grise valides jusqu'à la fin du créneau).
     */
    public Mono<Void> assertCrewQualified(UUID driverId, UUID vehicleId,
                                          LocalDateTime start, LocalDateTime end) {
        return assertSameFleet(driverId, vehicleId)
                .then(assertDriverPresent(driverId, start, end))
                .then(assertDriverLicensed(driverId, vehicleId, start, end))
                .then(assertDriverFileCompliant(driverId, start, end))
                .then(assertVehicleCompliant(vehicleId, start, end));
    }

    /**
     * Un trajet ou un poste associe un chauffeur et un véhicule de la même flotte : chaque flotte
     * garde ses ressources et son personnel séparés. Pour faire rouler un chauffeur sur le véhicule
     * d'une autre flotte, le gestionnaire le change d'abord de flotte.
     */
    public Mono<Void> assertSameFleet(UUID driverId, UUID vehicleId) {
        if (db == null || driverId == null || vehicleId == null) return Mono.empty();
        return db.sql("""
                        SELECT d.fleet_id AS driver_fleet, v.fleet_id AS vehicle_fleet,
                               fd.name AS driver_fleet_name, fv.name AS vehicle_fleet_name
                        FROM fleet.drivers d
                        CROSS JOIN fleet.vehicles v
                        LEFT JOIN fleet.fleets fd ON fd.id = d.fleet_id
                        LEFT JOIN fleet.fleets fv ON fv.id = v.fleet_id
                        WHERE d.user_id = :driver AND v.id = :vehicle
                        """)
                .bind("driver", driverId)
                .bind("vehicle", vehicleId)
                .map((row, meta) -> {
                    UUID df = row.get("driver_fleet", UUID.class);
                    UUID vf = row.get("vehicle_fleet", UUID.class);
                    return java.util.Objects.equals(df, vf) ? "" : (row.get("driver_fleet_name", String.class) + "|"
                            + row.get("vehicle_fleet_name", String.class));
                })
                .one()
                .flatMap(diff -> diff.isEmpty() ? Mono.<Void>empty() : Mono.<Void>error(DriverException.fleetMismatch(
                        diff.split("\\|", -1)[0], diff.split("\\|", -1)[1])));
    }

    /** Aucune absence (congé, arrêt maladie, suspension) sur les jours du créneau. */
    public Mono<Void> assertDriverPresent(UUID driverId, LocalDateTime start, LocalDateTime end) {
        java.time.LocalDate from = start.toLocalDate();
        java.time.LocalDate to = (end == null || OPEN_END.equals(end) ? start : end).toLocalDate();
        return absenceRepository.findOverlapping(driverId, from, to)
                .next()
                .flatMap(a -> Mono.<Void>error(DriverException.absent(a.getType(), a.getStartDate(), a.getEndDate())));
    }

    /** Pièces exigées du véhicule (socle légal + entreprise) approuvées et valides jusqu'à la fin du créneau. */
    public Mono<Void> assertVehicleCompliant(UUID vehicleId, LocalDateTime start, LocalDateTime end) {
        java.time.LocalDate validOn = (end == null || OPEN_END.equals(end) ? start : end).toLocalDate();
        return documentCompliance.gaps(DocumentCatalog.TargetType.VEHICLE, vehicleId, validOn)
                .flatMap(gaps -> gaps.isEmpty()
                        ? Mono.<Void>empty()
                        : Mono.<Void>error(com.yowyob.fleet.domain.exception.VehicleException.notCompliant(
                                gaps.stream()
                                        .map(g -> DocumentComplianceService.describe(DocumentCatalog.TargetType.VEHICLE, g))
                                        .collect(java.util.stream.Collectors.joining(", ")))));
    }

    /** Autres pièces exigées du chauffeur par l'entreprise (visite médicale, carte professionnelle…). */
    public Mono<Void> assertDriverFileCompliant(UUID driverId, LocalDateTime start, LocalDateTime end) {
        java.time.LocalDate validOn = (end == null || OPEN_END.equals(end) ? start : end).toLocalDate();
        return documentCompliance.gaps(DocumentCatalog.TargetType.DRIVER, driverId, validOn)
                .flatMap(gaps -> {
                    var others = gaps.stream().filter(g -> !DocumentCatalog.DRIVING_LICENSE.equals(g.docType())).toList();
                    return others.isEmpty()
                            ? Mono.<Void>empty()
                            : Mono.<Void>error(DriverException.documentsNotCompliant(others.stream()
                                    .map(g -> DocumentComplianceService.describe(DocumentCatalog.TargetType.DRIVER, g))
                                    .collect(java.util.stream.Collectors.joining(", "))));
                });
    }

    // ── Permis de conduire ───────────────────────────────────────────────────

    /**
     * Le chauffeur est-il autorisé à conduire ce véhicule sur tout le créneau ? Il faut un permis
     * enregistré, valide jusqu'à la fin du créneau (son début s'il est ouvert) et couvrant la
     * catégorie exigée par le type du véhicule.
     */
    public Mono<Void> assertDriverLicensed(UUID driverId, UUID vehicleId,
                                           LocalDateTime start, LocalDateTime end) {
        java.time.LocalDate validOn = (end == null || OPEN_END.equals(end) ? start : end).toLocalDate();
        Mono<String> requiredCategory = vehicleRepository.findById(vehicleId)
                .filter(v -> v.getVehicleTypeId() != null)
                .flatMap(v -> vehicleTypeRepository.findById(v.getVehicleTypeId()))
                .map(VehicleTypeEntity::getRequiredLicenseCategory)
                .defaultIfEmpty("");
        Mono<java.util.List<DocumentEntity>> licenses = documentCompliance.licensesInForce(driverId).collectList();
        return Mono.zip(requiredCategory, licenses).flatMap(t -> {
            String required = t.getT1();
            var all = t.getT2();
            if (all.isEmpty()) {
                return Mono.error(DriverException.noDrivingLicense());
            }
            var valid = all.stream()
                    .filter(d -> d.getExpiryDate() == null || !d.getExpiryDate().isBefore(validOn))
                    .toList();
            if (valid.isEmpty()) {
                return Mono.error(DriverException.drivingLicenseExpired(validOn));
            }
            boolean covered = valid.stream()
                    .anyMatch(d -> DrivingLicenseRules.covers(d.getLicenseCategories(), required));
            return covered ? Mono.<Void>empty() : Mono.error(DriverException.drivingLicenseCategoryMissing(required));
        });
    }

    // ── Engagements ouverts ──────────────────────────────────────────────────

    /** Trajet non terminé (planifié ou en cours) ou affectation en attente / en cours. */
    /**
     * Affectation qui engage encore la ressource : en cours, ou en attente sur une période pas
     * encore terminée. Une affectation jamais démarrée dont la fin est passée n'engage plus rien
     * (elle bloquait indéfiniment la vente d'un véhicule ou le départ d'un chauffeur).
     */
    static boolean isOpenCommitment(Assignment a) {
        return a.getStatus() == Assignment.Status.IN_PROGRESS
                || (a.getStatus() == Assignment.Status.PENDING
                    && (a.getEndDatetime() == null || a.getEndDatetime().isAfter(LocalDateTime.now())));
    }

    public Mono<Boolean> vehicleHasOpenCommitments(UUID vehicleId) {
        return tripRepository.existsActiveTripForVehicle(vehicleId)
                .flatMap(hasTrip -> Boolean.TRUE.equals(hasTrip)
                        ? Mono.just(true)
                        : assignmentPort.findByVehicleId(vehicleId).any(ResourceAvailabilityService::isOpenCommitment));
    }

    public Mono<Boolean> driverHasOpenCommitments(UUID driverId) {
        return tripRepository.existsActiveTripForDriver(driverId)
                .flatMap(hasTrip -> Boolean.TRUE.equals(hasTrip) ? Mono.just(true) : driverHasOpenCrewTrip(driverId))
                .flatMap(hasTrip -> Boolean.TRUE.equals(hasTrip)
                        ? Mono.just(true)
                        : assignmentPort.findByDriverId(driverId).any(ResourceAvailabilityService::isOpenCommitment));
    }

    // ── Chauffeur engageable ─────────────────────────────────────────────────

    /**
     * Un chauffeur ne peut être engagé (trajet, affectation, véhicule) que s'il fait partie des
     * effectifs (pas LEFT) et est rattaché à une flotte du périmètre de l'acteur.
     */
    public Mono<Void> assertDriverEngageable(UUID actorId, Driver driver,
                                             Supplier<? extends RuntimeException> onInactive) {
        if (!"ACTIVE".equals(driver.status()) || driver.fleetId() == null) {
            return Mono.error(onInactive.get());
        }
        if (db == null) return accessScope.assertFleetAccess(actorId, driver.fleetId());
        // Compte bloqué par le gestionnaire : le chauffeur reste dans l'effectif mais n'est plus engageable.
        return db.sql("SELECT COALESCE(is_active, TRUE) AS active FROM fleet.users WHERE id = :id")
                .bind("id", driver.userId())
                .map((row, meta) -> Boolean.TRUE.equals(row.get("active", Boolean.class)))
                .one()
                .defaultIfEmpty(true)
                .flatMap(active -> active
                        ? accessScope.assertFleetAccess(actorId, driver.fleetId())
                        : Mono.<Void>error(onInactive.get()));
    }

    /** Nom affiché d'un chauffeur dans les messages (« Prénom Nom »), « Ce conducteur » à défaut. */
    Mono<String> driverLabel(UUID driverId) {
        if (db == null || driverId == null) return Mono.just("Ce conducteur");
        return db.sql("SELECT TRIM(CONCAT(COALESCE(first_name, ''), ' ', COALESCE(last_name, ''))) AS n, username "
                        + "FROM fleet.users WHERE id = :id")
                .bind("id", driverId)
                .map((row, meta) -> {
                    String n = row.get("n", String.class);
                    String u = row.get("username", String.class);
                    return n != null && !n.isBlank() ? n : u != null && !u.isBlank() ? u : "Ce conducteur";
                })
                .one()
                .defaultIfEmpty("Ce conducteur")
                .onErrorReturn("Ce conducteur");
    }

    /** Plaque d'un véhicule dans les messages, « ce véhicule » à défaut. */
    Mono<String> vehicleLabel(UUID vehicleId) {
        if (db == null || vehicleId == null) return Mono.just("ce véhicule");
        return db.sql("SELECT license_plate AS p FROM fleet.vehicles WHERE id = :id")
                .bind("id", vehicleId)
                .map((row, meta) -> {
                    String p = row.get("p", String.class);
                    return p != null && !p.isBlank() ? p : "ce véhicule";
                })
                .one()
                .defaultIfEmpty("ce véhicule")
                .onErrorReturn("ce véhicule");
    }

    private static Mono<Void> fail(Boolean condition, Supplier<? extends RuntimeException> error) {
        return Boolean.TRUE.equals(condition) ? Mono.error(error.get()) : Mono.empty();
    }
}
