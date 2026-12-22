package com.yowyob.fleet.application.service;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * Chiffres globaux de la page d'accueil, lus dans la base (toutes entreprises confondues, aucun détail
 * nominatif) : véhicules en service, chauffeurs, trajets terminés, kilomètres parcourus.
 * Mis en cache 10 minutes : la page publique ne doit pas solliciter la base à chaque visite.
 */
@Service
public class PublicStatsService {

    public record PublicStats(long vehicles, long drivers, long completedTrips, long kilometers) {}

    private static final Duration TTL = Duration.ofMinutes(10);

    private final Mono<PublicStats> cached;

    public PublicStatsService(DatabaseClient db) {
        this.cached = db.sql("""
                        SELECT
                          (SELECT COUNT(*) FROM fleet.vehicles
                            WHERE deleted_at IS NULL AND COALESCE(status, '') <> 'RETIRED') AS vehicles,
                          (SELECT COUNT(*) FROM fleet.drivers) AS drivers,
                          (SELECT COUNT(*) FROM fleet.trips
                            WHERE deleted_at IS NULL AND status IN ('COMPLETED', 'CLOSED')) AS trips,
                          (SELECT COALESCE(ROUND(SUM(computed_distance_km)), 0) FROM fleet.trips
                            WHERE deleted_at IS NULL AND status IN ('COMPLETED', 'CLOSED')) AS km
                        """)
                .map((row, meta) -> new PublicStats(
                        number(row.get("vehicles")), number(row.get("drivers")),
                        number(row.get("trips")), number(row.get("km"))))
                .one()
                .cache(stats -> TTL, error -> Duration.ZERO, () -> Duration.ZERO);
    }

    public Mono<PublicStats> stats() {
        return cached;
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }
}
