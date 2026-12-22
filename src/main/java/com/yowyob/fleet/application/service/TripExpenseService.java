package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.TripExpenseException;
import com.yowyob.fleet.domain.model.Expense;
import com.yowyob.fleet.domain.model.TripExpenseRules;
import com.yowyob.fleet.domain.ports.in.ManageExpenseUseCase;
import com.yowyob.fleet.domain.ports.out.ExpensePersistencePort;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Frais rattachés au trajet : déclaration par le chauffeur du trajet ou un gestionnaire de sa flotte,
 * et vue des frais du trajet avec leurs totaux. Le circuit d'approbation reste celui d'ExpenseService
 * (reçu obligatoire pour approuver, seuil administrateur, personne n'approuve son propre frais, budgets).
 */
@Service
@RequiredArgsConstructor
public class TripExpenseService {

    private static final Set<Expense.ExpenseType> AUTOMATIC =
            Set.of(Expense.ExpenseType.FUEL, Expense.ExpenseType.MAINTENANCE, Expense.ExpenseType.INCIDENT);

    private final DatabaseClient db;
    private final ManageExpenseUseCase expenses;
    private final ExpensePersistencePort expensePersistence;
    private final AccessScopeService accessScope;

    /** Clock override for tests. */
    Supplier<LocalDateTime> clock = LocalDateTime::now;

    // ── Modèles ──────────────────────────────────────────────────────────────

    /** Trajet lu en base, statut en chaîne (RETURN_DECLARED sans dépendre de l'énumération). */
    public record TripRef(UUID id, String code, UUID vehicleId, String vehiclePlate, UUID driverId, UUID fleetId,
                          String status, LocalDateTime departedAt, LocalDateTime endedAt, BigDecimal fuelConsumed) {
        TripExpenseRules.TripWindow window() {
            return new TripExpenseRules.TripWindow(status, departedAt, endedAt);
        }
    }

    public record DeclareCommand(Expense.ExpenseType expenseType, BigDecimal amount, String description,
                                 LocalDateTime expenseDate, UUID vehicleId, UUID driverId,
                                 String receiptUrl, String receiptName, String receiptMime) {
    }

    /** Frais d'un trajet et leurs totaux ; carburant consommé (L) une fois le retour connu. */
    public record TripExpensesView(TripRef trip, boolean canDeclare, LocalDateTime declarableUntil,
                                   List<Expense> expenses, TripExpenseRules.Totals totals,
                                   BigDecimal fuelConsumedLiters, BigDecimal refueledLiters) {
    }

    static final String TRIP_SQL = """
            SELECT t.id, t.trip_code, t.vehicle_id, v.license_plate, t.driver_id, t.fleet_id, t.status,
                   COALESCE(t.departure_registered_at, t.start_date + t.start_time) AS departed_at,
                   CASE WHEN t.status IN ('RETURN_DECLARED', 'COMPLETED')
                        THEN COALESCE(t.end_date + t.end_time, t.return_registered_at) END AS ended_at,
                   t.computed_fuel_consumed
            FROM fleet.trips t LEFT JOIN fleet.vehicles v ON v.id = t.vehicle_id
            WHERE t.id = :id AND t.deleted_at IS NULL
            """;

    static final String REFUELED_SQL = """
            SELECT COALESCE(SUM(r.quantity), 0) AS liters FROM fleet.expenses e
            JOIN fleet.fuel_recharges r ON r.id = e.source_id
            WHERE e.trip_id = :trip AND e.expense_type = 'FUEL' AND e.status <> 'REJECTED'
            """;

    // ── Lecture ──────────────────────────────────────────────────────────────

    public Mono<TripRef> load(UUID tripId) {
        return db.sql(TRIP_SQL).bind("id", tripId)
                .map((row, meta) -> new TripRef(
                        row.get("id", UUID.class), row.get("trip_code", String.class),
                        row.get("vehicle_id", UUID.class), row.get("license_plate", String.class),
                        row.get("driver_id", UUID.class), row.get("fleet_id", UUID.class),
                        row.get("status", String.class), row.get("departed_at", LocalDateTime.class),
                        row.get("ended_at", LocalDateTime.class), row.get("computed_fuel_consumed", BigDecimal.class)))
                .one()
                .switchIfEmpty(Mono.error(TripExpenseException.tripNotFound(tripId)));
    }

    /** Chauffeur du trajet (true) ou gestionnaire de sa flotte (false) ; sinon TEX_708. */
    Mono<Boolean> access(TripRef trip, UUID actorId) {
        return accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId).flatMap(localId ->
                trip.driverId() != null && (trip.driverId().equals(localId) || trip.driverId().equals(actorId))
                        ? Mono.just(true)
                        : accessScope.assertTripFleetAccess(actorId, trip.fleetId())
                                .onErrorMap(e -> e instanceof DomainException || e instanceof AccessDeniedException,
                                        e -> TripExpenseException.forbidden())
                                .thenReturn(false));
    }

    public Mono<TripExpensesView> view(UUID tripId, UUID actorId) {
        return load(tripId).flatMap(trip -> access(trip, actorId).then(Mono.zip(
                        expensePersistence.findByTripId(tripId).collectList(),
                        db.sql(REFUELED_SQL).bind("trip", tripId)
                                .map((row, meta) -> row.get("liters", BigDecimal.class))
                                .one().defaultIfEmpty(BigDecimal.ZERO))
                .map(t -> {
                    LocalDateTime now = clock.get();
                    return new TripExpensesView(trip, TripExpenseRules.acceptsExpenses(trip.window(), now),
                            trip.window().declarableUntil(), t.getT1(), TripExpenseRules.totals(t.getT1()),
                            trip.fuelConsumed(), t.getT2());
                })));
    }

    // ── Déclaration ──────────────────────────────────────────────────────────

    /**
     * Frais manuel rattaché au trajet : même véhicule et même flotte que le trajet, trajet parti,
     * arrivé, retour déclaré, ou terminé depuis moins de 48 h, date entre le départ réel et la fin
     * réelle + 48 h. Un chauffeur déclare pour lui-même ; un gestionnaire l'attribue par défaut au
     * chauffeur du trajet.
     */
    public Mono<Expense> declare(UUID tripId, UUID actorId, DeclareCommand cmd) {
        if (cmd.expenseType() == null) {
            return Mono.error(com.yowyob.fleet.domain.exception.BudgetException.expenseTypeRequired());
        }
        if (AUTOMATIC.contains(cmd.expenseType())) {
            return Mono.error(TripExpenseException.automaticType());
        }
        return load(tripId).flatMap(trip -> access(trip, actorId).flatMap(isDriver -> {
            LocalDateTime now = clock.get();
            LocalDateTime date = cmd.expenseDate() != null ? cmd.expenseDate() : now;
            try {
                TripExpenseRules.assertAcceptsExpenses(trip.window(), now);
                TripExpenseRules.assertDateInWindow(trip.window(), date, now);
            } catch (TripExpenseException e) {
                return Mono.error(e);
            }
            if (trip.vehicleId() == null || (cmd.vehicleId() != null && !cmd.vehicleId().equals(trip.vehicleId()))) {
                return Mono.error(TripExpenseException.vehicleMismatch());
            }
            return vehicleFleet(trip.vehicleId()).flatMap(fleet -> {
                if (trip.fleetId() != null && !Objects.equals(fleet.orElse(null), trip.fleetId())) {
                    return Mono.<Expense>error(TripExpenseException.fleetMismatch());
                }
                UUID driverId = Boolean.TRUE.equals(isDriver) ? null
                        : (cmd.driverId() != null ? cmd.driverId() : trip.driverId());
                return expenses.createManualExpense(new ManageExpenseUseCase.CreateManualExpenseCommand(
                        cmd.expenseType(), cmd.amount(), cmd.description(), date, trip.vehicleId(), driverId, actorId,
                        cmd.receiptUrl(), cmd.receiptName(), cmd.receiptMime(), tripId));
            });
        }));
    }

    private Mono<java.util.Optional<UUID>> vehicleFleet(UUID vehicleId) {
        return db.sql("SELECT fleet_id FROM fleet.vehicles WHERE id = :v AND deleted_at IS NULL")
                .bind("v", vehicleId)
                .map((row, meta) -> java.util.Optional.ofNullable(row.get("fleet_id", UUID.class)))
                .one()
                .switchIfEmpty(Mono.error(TripExpenseException.vehicleMismatch()));
    }
}
