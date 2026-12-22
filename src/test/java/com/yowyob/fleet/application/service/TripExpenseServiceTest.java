package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.Expense;
import com.yowyob.fleet.domain.ports.in.ManageExpenseUseCase;
import com.yowyob.fleet.domain.ports.out.ExpensePersistencePort;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class TripExpenseServiceTest {

    static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 26, 12, 0);

    FakeDb db = new FakeDb();
    ManageExpenseUseCase expenses = Reactive.mock(ManageExpenseUseCase.class);
    ExpensePersistencePort persistence = Reactive.mock(ExpensePersistencePort.class);
    AccessScopeService access = Reactive.mock(AccessScopeService.class);
    TripExpenseService service;

    UUID tripId = UUID.randomUUID();
    UUID vehicle = UUID.randomUUID();
    UUID fleet = UUID.randomUUID();
    UUID driver = UUID.randomUUID();
    UUID manager = UUID.randomUUID();
    UUID stranger = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new TripExpenseService(db.client, expenses, persistence, access);
        service.clock = () -> NOW;
        when(access.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(access.assertTripFleetAccess(eq(manager), any())).thenReturn(Mono.empty());
        when(access.assertTripFleetAccess(eq(stranger), any())).thenReturn(Mono.error(TripException.forbidden()));
        when(expenses.createManualExpense(any())).thenAnswer(inv -> {
            ManageExpenseUseCase.CreateManualExpenseCommand c = inv.getArgument(0);
            Expense e = new Expense(UUID.randomUUID(), c.expenseType(), c.amount(), c.description(), c.expenseDate(),
                    Expense.SourceType.MANUAL, null, c.vehicleId(), "LT 1", fleet, manager, c.driverId(), null, null);
            e.setTripId(c.tripId());
            return Mono.just(e);
        });
        db.on("FROM fleet.vehicles WHERE id", row("fleet_id", fleet));
        trip("DEPARTED", null);
    }

    void trip(String status, LocalDateTime ended) {
        db.on("FROM fleet.trips t", row("id", tripId, "trip_code", "TRJ-1", "vehicle_id", vehicle, "license_plate", "LT 1",
                "driver_id", driver, "fleet_id", fleet, "status", status, "departed_at", NOW.minusHours(5),
                "ended_at", ended, "computed_fuel_consumed", ended != null ? new BigDecimal("12.5") : null));
    }

    TripExpenseService.DeclareCommand cmd(Expense.ExpenseType type, LocalDateTime date) {
        return new TripExpenseService.DeclareCommand(type, new BigDecimal("1500"), "Péage", date, null, null,
                "/api/v1/files/r.jpg", "r.jpg", "image/jpeg");
    }

    static void assertCode(Throwable e, String code) {
        assertThat(e).isInstanceOf(DomainException.class);
        assertThat(((DomainException) e).getBusinessCode()).isEqualTo(code);
    }

    @Test
    @DisplayName("The trip driver declares a toll: the expense is linked to the trip and its vehicle")
    void driverDeclares() {
        StepVerifier.create(service.declare(tripId, driver, cmd(Expense.ExpenseType.TOLL, null)))
                .assertNext(e -> assertThat(e.getTripId()).isEqualTo(tripId))
                .verifyComplete();
        ArgumentCaptor<ManageExpenseUseCase.CreateManualExpenseCommand> c =
                ArgumentCaptor.forClass(ManageExpenseUseCase.CreateManualExpenseCommand.class);
        verify(expenses).createManualExpense(c.capture());
        assertThat(c.getValue().vehicleId()).isEqualTo(vehicle);
        assertThat(c.getValue().createdBy()).isEqualTo(driver);
        assertThat(c.getValue().expenseDate()).isEqualTo(NOW);
        assertThat(c.getValue().receiptUrl()).isEqualTo("/api/v1/files/r.jpg");
        verify(access, never()).assertTripFleetAccess(any(), any());
    }

    @Test
    @DisplayName("A fleet manager declares on behalf of the trip driver by default")
    void managerDeclares() {
        trip("COMPLETED", NOW.minusHours(10));
        StepVerifier.create(service.declare(tripId, manager, cmd(Expense.ExpenseType.LODGING, NOW.minusHours(2))))
                .expectNextCount(1).verifyComplete();
        ArgumentCaptor<ManageExpenseUseCase.CreateManualExpenseCommand> c =
                ArgumentCaptor.forClass(ManageExpenseUseCase.CreateManualExpenseCommand.class);
        verify(expenses).createManualExpense(c.capture());
        assertThat(c.getValue().driverId()).isEqualTo(driver);
        assertThat(c.getValue().createdBy()).isEqualTo(manager);
        assertThat(c.getValue().tripId()).isEqualTo(tripId);
    }

    @Test
    @DisplayName("Someone neither driver nor fleet manager is refused")
    void strangerRefused() {
        StepVerifier.create(service.declare(tripId, stranger, cmd(Expense.ExpenseType.TOLL, null)))
                .expectErrorSatisfies(e -> assertCode(e, "TEX_708")).verify();
        StepVerifier.create(service.view(tripId, stranger))
                .expectErrorSatisfies(e -> assertCode(e, "TEX_708")).verify();
    }

    @Test
    @DisplayName("Trip status, period, date, vehicle and type rules are enforced")
    void rules() {
        StepVerifier.create(service.declare(tripId, driver, cmd(Expense.ExpenseType.FUEL, null)))
                .expectErrorSatisfies(e -> assertCode(e, "TEX_709")).verify();
        StepVerifier.create(service.declare(tripId, driver, cmd(Expense.ExpenseType.TOLL, NOW.minusHours(6))))
                .expectErrorSatisfies(e -> assertCode(e, "TEX_705")).verify();
        StepVerifier.create(service.declare(tripId, driver, new TripExpenseService.DeclareCommand(Expense.ExpenseType.TOLL,
                        BigDecimal.TEN, null, null, UUID.randomUUID(), null, null, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, "TEX_706")).verify();
        db.on("FROM fleet.vehicles WHERE id", row("fleet_id", UUID.randomUUID()));
        StepVerifier.create(service.declare(tripId, driver, cmd(Expense.ExpenseType.TOLL, null)))
                .expectErrorSatisfies(e -> assertCode(e, "TEX_707")).verify();
        trip("SCHEDULED", null);
        StepVerifier.create(service.declare(tripId, driver, cmd(Expense.ExpenseType.TOLL, null)))
                .expectErrorSatisfies(e -> assertCode(e, "TEX_702")).verify();
        trip("CANCELLED", null);
        StepVerifier.create(service.declare(tripId, driver, cmd(Expense.ExpenseType.TOLL, null)))
                .expectErrorSatisfies(e -> assertCode(e, "TEX_703")).verify();
        trip("COMPLETED", NOW.minusHours(49));
        StepVerifier.create(service.declare(tripId, driver, cmd(Expense.ExpenseType.TOLL, null)))
                .expectErrorSatisfies(e -> assertCode(e, "TEX_704")).verify();
        db.on("FROM fleet.trips t");
        StepVerifier.create(service.declare(tripId, driver, cmd(Expense.ExpenseType.TOLL, null)))
                .expectErrorSatisfies(e -> assertCode(e, "TEX_701")).verify();
        verify(expenses, never()).createManualExpense(any());
    }

    @Test
    @DisplayName("The trip view lists expenses with totals, fuel consumed and the declaration deadline")
    void view() {
        trip("COMPLETED", NOW.minusHours(10));
        Expense toll = new Expense(UUID.randomUUID(), Expense.ExpenseType.TOLL, new BigDecimal("500"), null, NOW,
                Expense.SourceType.MANUAL, null, vehicle, "LT 1", fleet, manager, driver, null, null);
        when(persistence.findByTripId(tripId)).thenReturn(Flux.just(toll));
        db.on("JOIN fleet.fuel_recharges r", row("liters", new BigDecimal("30")));
        StepVerifier.create(service.view(tripId, manager))
                .assertNext(v -> {
                    assertThat(v.canDeclare()).isTrue();
                    assertThat(v.declarableUntil()).isEqualTo(NOW.plusHours(38));
                    assertThat(v.expenses()).containsExactly(toll);
                    assertThat(v.totals().overall().pending()).isEqualByComparingTo("500");
                    assertThat(v.fuelConsumedLiters()).isEqualByComparingTo("12.5");
                    assertThat(v.refueledLiters()).isEqualByComparingTo("30");
                    assertThat(v.trip().code()).isEqualTo("TRJ-1");
                })
                .verifyComplete();
        trip("MISSED", null);
        when(persistence.findByTripId(tripId)).thenReturn(Flux.empty());
        StepVerifier.create(service.view(tripId, driver))
                .assertNext(v -> assertThat(v.canDeclare()).isFalse())
                .verifyComplete();
    }
}
