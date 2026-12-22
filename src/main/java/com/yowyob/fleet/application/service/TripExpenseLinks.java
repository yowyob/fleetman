package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.model.Expense;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Liaison automatique d'une dépense générée à son trajet (migration 082) :
 * <ul>
 *   <li>FUEL : le plein (source) a été fait pendant un trajet du véhicule, entre son départ réel
 *       et son retour (ou maintenant si le trajet est encore en cours) ;</li>
 *   <li>coût d'incident : le trajet du dossier de l'incident, s'il en a un.</li>
 * </ul>
 * Une liaison impossible (aucun trajet, erreur de lecture) laisse simplement la dépense sans trajet.
 */
final class TripExpenseLinks {

    private TripExpenseLinks() {
    }

    /** Trajet du véhicule pendant lequel le plein {@code rechargeId} a été fait. */
    static final String FUEL_TRIP_SQL = """
            SELECT t.id AS trip_id FROM fleet.fuel_recharges r
            JOIN fleet.trips t ON t.vehicle_id = r.vehicle_id
            WHERE r.id = :recharge AND t.deleted_at IS NULL
              AND t.status IN ('DEPARTED', 'ARRIVED', 'RETURN_DECLARED', 'COMPLETED')
              AND COALESCE(t.departure_registered_at, t.start_date + t.start_time) <= r.recharge_date_time
              AND (t.status IN ('DEPARTED', 'ARRIVED')
                   OR r.recharge_date_time <= COALESCE(t.end_date + t.end_time, t.return_registered_at))
            ORDER BY COALESCE(t.departure_registered_at, t.start_date + t.start_time) DESC
            LIMIT 1
            """;

    static final String INCIDENT_TRIP_SQL =
            "SELECT trip_id FROM fleet.incident_cases WHERE incident_id = :incident AND trip_id IS NOT NULL";

    /** Dépense générée depuis une opération : seul le carburant suit un trajet. */
    static Mono<Expense> linkAuto(DatabaseClient db, Expense expense) {
        if (expense.getTripId() != null || expense.getSourceId() == null
                || expense.getExpenseType() != Expense.ExpenseType.FUEL) {
            return Mono.just(expense);
        }
        return resolve(db.sql(FUEL_TRIP_SQL).bind("recharge", expense.getSourceId()), expense);
    }

    /** Coût réel d'un incident : il suit le trajet du dossier. */
    static Mono<Expense> linkIncident(DatabaseClient db, Expense expense, UUID incidentId) {
        if (expense.getTripId() != null || incidentId == null) {
            return Mono.just(expense);
        }
        return resolve(db.sql(INCIDENT_TRIP_SQL).bind("incident", incidentId), expense);
    }

    private static Mono<Expense> resolve(DatabaseClient.GenericExecuteSpec spec, Expense expense) {
        return spec.map((row, meta) -> row.get("trip_id", UUID.class))
                .first()
                .doOnNext(expense::setTripId)
                .thenReturn(expense)
                .onErrorReturn(expense)
                .defaultIfEmpty(expense);
    }
}
