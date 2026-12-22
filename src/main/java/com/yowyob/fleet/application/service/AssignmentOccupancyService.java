package com.yowyob.fleet.application.service;

import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Occupation des chauffeurs et véhicules d'une flotte sur un ou plusieurs créneaux, pour que le
 * formulaire de poste signale d'emblée les ressources déjà prises au lieu de laisser le
 * gestionnaire les choisir puis échouer. Mêmes règles que
 * {@link ResourceAvailabilityService#assertAssignmentSlotFree} : poste actif qui chevauche, trajet
 * non terminé qui chevauche (le binôme du trajet reste autorisé), place d'équipier sur un trajet.
 */
@Service
@RequiredArgsConstructor
public class AssignmentOccupancyService {

    /** Créneau demandé (heure locale). */
    public record Slot(LocalDateTime start, LocalDateTime end) {}

    public enum Resource { DRIVER, VEHICLE }

    public enum Reason { ASSIGNMENT, TRIP, CREW }

    /**
     * Une ressource prise : par quoi ({@code reason}), avec quel partenaire (véhicule du chauffeur,
     * chauffeur du véhicule ; absent pour l'équipage) et sur quel créneau réel.
     */
    public record Busy(Resource resource, UUID resourceId, Reason reason, UUID partnerId, String partnerLabel,
                       LocalDateTime busyStart, LocalDateTime busyEnd, LocalDateTime requestedStart) {}

    public static final int MAX_SLOTS = 62;

    private final DatabaseClient db;

    public Flux<Busy> find(UUID fleetId, List<Slot> slots, UUID excludeAssignmentId) {
        return Flux.fromIterable(slots.subList(0, Math.min(slots.size(), MAX_SLOTS)))
                .filter(s -> s.start() != null && s.end() != null && s.end().isAfter(s.start()))
                .concatMap(s -> Flux.concat(assignments(fleetId, s, excludeAssignmentId), trips(fleetId, s), crew(fleetId, s)));
    }

    private static final String FLEET_DRIVERS = "SELECT user_id FROM fleet.drivers WHERE fleet_id = :fleet AND deleted_at IS NULL";
    private static final String FLEET_VEHICLES = "SELECT id FROM fleet.vehicles WHERE fleet_id = :fleet AND deleted_at IS NULL";
    private static final String DRIVER_NAME = "NULLIF(TRIM(CONCAT(COALESCE(u.first_name, ''), ' ', COALESCE(u.last_name, ''))), '')";

    private Flux<Busy> assignments(UUID fleetId, Slot s, UUID excludeId) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        SELECT a.driver_id, a.vehicle_id, a.start_datetime, a.end_datetime, v.license_plate,
                               %s AS driver_name
                        FROM fleet.assignments a
                        LEFT JOIN fleet.vehicles v ON v.id = a.vehicle_id
                        LEFT JOIN fleet.users u ON u.id = a.driver_id
                        WHERE a.status IN ('PENDING', 'IN_PROGRESS')
                          AND a.start_datetime < :slotEnd AND a.end_datetime > :slotStart
                          AND (:excludeId IS NULL OR a.id <> :excludeId)
                          AND (a.driver_id IN (%s) OR a.vehicle_id IN (%s))
                        """.formatted(DRIVER_NAME, FLEET_DRIVERS, FLEET_VEHICLES))
                .bind("fleet", fleetId)
                .bind("slotStart", s.start())
                .bind("slotEnd", s.end());
        spec = excludeId != null ? spec.bind("excludeId", excludeId) : spec.bindNull("excludeId", UUID.class);
        return spec.map((row, meta) -> new Object[]{
                        row.get("driver_id", UUID.class), row.get("vehicle_id", UUID.class),
                        row.get("start_datetime", LocalDateTime.class), row.get("end_datetime", LocalDateTime.class),
                        row.get("license_plate", String.class), row.get("driver_name", String.class)})
                .all()
                .concatMap(r -> pair(Reason.ASSIGNMENT, r, s));
    }

    private Flux<Busy> trips(UUID fleetId, Slot s) {
        return db.sql("""
                        SELECT t.driver_id, t.vehicle_id, %s AS busy_start, t.scheduled_return_datetime AS busy_end,
                               v.license_plate, %s AS driver_name
                        FROM fleet.trips t
                        LEFT JOIN fleet.vehicles v ON v.id = t.vehicle_id
                        LEFT JOIN fleet.users u ON u.id = t.driver_id
                        WHERE %s AND %s < :slotEnd AND %s > :slotStart
                          AND (t.driver_id IN (%s) OR t.vehicle_id IN (%s))
                        """.formatted(TripR2dbcRepository.SLOT_START, DRIVER_NAME, TripR2dbcRepository.OPEN_TRIP,
                        TripR2dbcRepository.SLOT_START, TripR2dbcRepository.SLOT_END, FLEET_DRIVERS, FLEET_VEHICLES))
                .bind("fleet", fleetId)
                .bind("slotStart", s.start())
                .bind("slotEnd", s.end())
                .bind("now", LocalDateTime.now())
                .bindNull("excludeTripId", UUID.class)
                .map((row, meta) -> new Object[]{
                        row.get("driver_id", UUID.class), row.get("vehicle_id", UUID.class),
                        row.get("busy_start", LocalDateTime.class), row.get("busy_end", LocalDateTime.class),
                        row.get("license_plate", String.class), row.get("driver_name", String.class)})
                .all()
                .concatMap(r -> pair(Reason.TRIP, r, s));
    }

    private Flux<Busy> crew(UUID fleetId, Slot s) {
        return db.sql("""
                        SELECT c.driver_id, %s AS busy_start, t.scheduled_return_datetime AS busy_end, v.license_plate
                        FROM fleet.trip_crew c
                        JOIN fleet.trips t ON t.id = c.trip_id
                        LEFT JOIN fleet.vehicles v ON v.id = t.vehicle_id
                        WHERE c.removed_at IS NULL AND c.driver_id IN (%s)
                          AND %s AND %s < :slotEnd AND %s > :slotStart
                        """.formatted(TripR2dbcRepository.SLOT_START, FLEET_DRIVERS, TripR2dbcRepository.OPEN_TRIP,
                        TripR2dbcRepository.SLOT_START, TripR2dbcRepository.SLOT_END))
                .bind("fleet", fleetId)
                .bind("slotStart", s.start())
                .bind("slotEnd", s.end())
                .bind("now", LocalDateTime.now())
                .bindNull("excludeTripId", UUID.class)
                .map((row, meta) -> new Busy(Resource.DRIVER, row.get("driver_id", UUID.class), Reason.CREW, null,
                        row.get("license_plate", String.class), row.get("busy_start", LocalDateTime.class),
                        row.get("busy_end", LocalDateTime.class), s.start()))
                .all();
    }

    /** Un poste ou un trajet occupe son chauffeur (partenaire : le véhicule) et son véhicule (partenaire : le chauffeur). */
    private static Flux<Busy> pair(Reason reason, Object[] r, Slot s) {
        UUID driver = (UUID) r[0];
        UUID vehicle = (UUID) r[1];
        LocalDateTime start = (LocalDateTime) r[2];
        LocalDateTime end = (LocalDateTime) r[3];
        Flux<Busy> out = Flux.empty();
        if (driver != null) {
            out = out.concatWith(Mono.just(new Busy(Resource.DRIVER, driver, reason, vehicle, (String) r[4], start, end, s.start())));
        }
        if (vehicle != null) {
            out = out.concatWith(Mono.just(new Busy(Resource.VEHICLE, vehicle, reason, driver, (String) r[5], start, end, s.start())));
        }
        return out;
    }
}
