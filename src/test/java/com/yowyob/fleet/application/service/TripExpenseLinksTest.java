package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.model.Expense;
import com.yowyob.fleet.testsupport.FakeDb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.assertj.core.api.Assertions.assertThat;

class TripExpenseLinksTest {

    FakeDb db = new FakeDb();
    UUID trip = UUID.randomUUID();

    static Expense auto(Expense.ExpenseType type, UUID source) {
        return new Expense(null, type, new BigDecimal("1000"), null, LocalDateTime.now(), Expense.SourceType.AUTO, source,
                UUID.randomUUID(), "LT 1", UUID.randomUUID(), UUID.randomUUID(), null, null, null);
    }

    @Test
    @DisplayName("A fuel expense follows the trip during which the refuel was made")
    void fuelLinked() {
        UUID recharge = UUID.randomUUID();
        db.on("FROM fleet.fuel_recharges r", row("trip_id", trip));
        StepVerifier.create(TripExpenseLinks.linkAuto(db.client, auto(Expense.ExpenseType.FUEL, recharge)))
                .assertNext(e -> assertThat(e.getTripId()).isEqualTo(trip))
                .verifyComplete();
        assertThat(db.last("FROM fleet.fuel_recharges r").bindings()).containsEntry("recharge", recharge);
    }

    @Test
    @DisplayName("Without a matching trip, or for maintenance, the expense stays unlinked")
    void notLinked() {
        StepVerifier.create(TripExpenseLinks.linkAuto(db.client, auto(Expense.ExpenseType.FUEL, UUID.randomUUID())))
                .assertNext(e -> assertThat(e.getTripId()).isNull())
                .verifyComplete();
        db.on("FROM fleet.fuel_recharges r", row("trip_id", trip));
        StepVerifier.create(TripExpenseLinks.linkAuto(db.client, auto(Expense.ExpenseType.MAINTENANCE, UUID.randomUUID())))
                .assertNext(e -> assertThat(e.getTripId()).isNull())
                .verifyComplete();
        db.onError("FROM fleet.fuel_recharges r", new IllegalStateException("down"));
        StepVerifier.create(TripExpenseLinks.linkAuto(db.client, auto(Expense.ExpenseType.FUEL, UUID.randomUUID())))
                .assertNext(e -> assertThat(e.getTripId()).isNull())
                .verifyComplete();
    }

    @Test
    @DisplayName("An incident cost follows the trip of its case")
    void incidentLinked() {
        UUID incident = UUID.randomUUID();
        db.on("FROM fleet.incident_cases", row("trip_id", trip));
        StepVerifier.create(TripExpenseLinks.linkIncident(db.client, auto(Expense.ExpenseType.INCIDENT, incident), incident))
                .assertNext(e -> assertThat(e.getTripId()).isEqualTo(trip))
                .verifyComplete();
        StepVerifier.create(TripExpenseLinks.linkIncident(db.client, auto(Expense.ExpenseType.INCIDENT, null), null))
                .assertNext(e -> assertThat(e.getTripId()).isNull())
                .verifyComplete();
    }
}
