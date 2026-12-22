package com.yowyob.fleet.infrastructure.adapters.inbound.messaging;

import com.yowyob.fleet.application.service.TripNotifier;
import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder;
import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.MissionChange;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Automatismes du planning (toutes les 5 minutes et au démarrage) :
 *   * un trajet planifié non parti 2 h après l'heure prévue devient « manqué » (MISSED) ; le
 *     gestionnaire de la flotte et le chauffeur sont notifiés ;
 *   * un poste dont l'heure de fin est passée se termine : COMPLETED avec km = somme des trajets
 *     terminés qui lui sont rattachés ; un poste jamais démarré dont tous les trajets ont été
 *     manqués devient NO_SHOW. Un poste dont un trajet est encore en cours attend son retour.
 */
@Component
@RequiredArgsConstructor
public class PlanningAutomationJob {

    private static final Logger log = LoggerFactory.getLogger(PlanningAutomationJob.class);
    static final int MISSED_AFTER_HOURS = 2;
    /** Un planning publié est archivé ce nombre de jours après la fin de sa période, une fois ses postes clos. */
    static final int ARCHIVE_AFTER_DAYS = 3;

    private final DatabaseClient db;
    private final TripNotifier tripNotifier;
    /** Événements des applications clientes : missions passées MISSED (publiées en un lot). */
    private final IntegrationEventRecorder events;

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        run();
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    public void run() {
        // Horloge applicative : les dates de trajet et de poste sont enregistrées en heure locale.
        LocalDateTime now = LocalDateTime.now();
        markMissedTrips(now)
                .then(closeEndedShifts(now))
                .then(archiveEndedSchedules(now))
                .onErrorResume(e -> {
                    log.warn("Automatismes du planning ignorés : {}", e.getMessage());
                    return Mono.empty();
                })
                .subscribe();
    }

    Mono<Void> markMissedTrips(LocalDateTime now) {
        // Le gestionnaire ET le chauffeur sont prévenus (TRIP_MISSED, tripId), via le service commun.
        return db.sql("""
                UPDATE fleet.trips t
                SET status = 'MISSED',
                    cancel_reason = 'Non parti ' || :hours || ' h après l''heure de départ prévue'
                WHERE t.status = 'SCHEDULED' AND t.deleted_at IS NULL
                  AND (t.start_date + COALESCE(t.start_time, TIME '00:00')) < :limit
                RETURNING t.id, t.trip_code, t.fleet_id, t.driver_id, t.cancel_reason
                """)
                .bind("hours", MISSED_AFTER_HOURS)
                .bind("limit", now.minusHours(MISSED_AFTER_HOURS))
                .map((row, meta) -> new MissedTrip(row.get("id", UUID.class), row.get("trip_code", String.class),
                        row.get("fleet_id", UUID.class), row.get("driver_id", UUID.class),
                        row.get("cancel_reason", String.class)))
                .all()
                .collectList()
                // Les missions manquées partent en un seul lot d'événements, publié même si une notification échoue.
                .flatMap(missed -> events.record(missed.stream()
                                .map(m -> new MissionChange(m.id(), "SCHEDULED", "MISSED", null, m.reason()))
                                .toList())
                        .thenReturn(missed))
                .flatMapMany(Flux::fromIterable)
                .concatMap(m -> tripNotifier.missed(m.id(), m.code(), m.fleetId(), m.driverId(), MISSED_AFTER_HOURS)
                        .thenReturn(m))
                .count()
                .doOnNext(n -> {
                    if (n > 0) log.info("⏱️ {} trajet(s) marqué(s) manqué(s)", n);
                })
                .then();
    }

    record MissedTrip(UUID id, String code, UUID fleetId, UUID driverId, String reason) {}

    Mono<Void> closeEndedShifts(LocalDateTime now) {
        String ended = """
                a.status IN ('PENDING', 'IN_PROGRESS') AND a.end_datetime < :now
                AND NOT EXISTS (SELECT 1 FROM fleet.trips t WHERE t.assignment_id = a.id
                                AND t.deleted_at IS NULL AND t.status IN ('SCHEDULED', 'DEPARTED', 'ARRIVED'))
                """;
        Mono<Long> noShows = db.sql("""
                UPDATE fleet.assignments a SET status = 'NO_SHOW', updated_at = :now
                WHERE a.status = 'PENDING' AND\s""" + ended + """
                  AND EXISTS (SELECT 1 FROM fleet.trips t WHERE t.assignment_id = a.id AND t.status = 'MISSED')
                  AND NOT EXISTS (SELECT 1 FROM fleet.trips t WHERE t.assignment_id = a.id AND t.status = 'COMPLETED')
                """)
                .bind("now", now)
                .fetch().rowsUpdated();
        Mono<Long> completed = db.sql("""
                UPDATE fleet.assignments a SET status = 'COMPLETED', updated_at = :now,
                    actual_km = (SELECT COALESCE(SUM(COALESCE(t.computed_distance_km, t.distance_km, 0)), 0)
                                 FROM fleet.trips t
                                 WHERE t.assignment_id = a.id AND t.status = 'COMPLETED' AND t.deleted_at IS NULL)
                WHERE\s""" + ended)
                .bind("now", now)
                .fetch().rowsUpdated();
        return noShows.then(completed)
                .doOnNext(n -> {
                    if (n > 0) log.info("🗓️ {} poste(s) terminé(s) automatiquement", n);
                })
                .then();
    }

    Mono<Void> archiveEndedSchedules(LocalDateTime now) {
        return db.sql("""
                UPDATE fleet.schedules s SET status = 'ARCHIVED', updated_at = :now
                WHERE s.status = 'PUBLISHED' AND s.end_date < :limit
                  AND NOT EXISTS (SELECT 1 FROM fleet.assignments a
                                  WHERE a.schedule_id = s.id AND a.status IN ('PENDING', 'IN_PROGRESS'))
                """)
                .bind("now", now)
                .bind("limit", now.toLocalDate().minusDays(ARCHIVE_AFTER_DAYS))
                .fetch().rowsUpdated()
                .doOnNext(n -> {
                    if (n > 0) log.info("🗄️ {} planning(s) archivé(s) automatiquement", n);
                })
                .then();
    }
}
