package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.BudgetException;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.OperationException;
import com.yowyob.fleet.domain.model.Budget;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.Expense;
import com.yowyob.fleet.domain.model.FuelRecharge;
import com.yowyob.fleet.domain.model.Vehicle;
import com.yowyob.fleet.domain.ports.in.ManageBudgetUseCase.CreateBudgetCommand;
import com.yowyob.fleet.domain.ports.in.ManageBudgetUseCase.UpdateBudgetCommand;
import com.yowyob.fleet.domain.ports.in.ManageExpenseUseCase;
import com.yowyob.fleet.domain.ports.in.ManageFuelRechargeUseCase.CreateFuelRechargeCommand;
import com.yowyob.fleet.domain.ports.in.ManageFuelRechargeUseCase.UpdateFuelRechargeCommand;
import com.yowyob.fleet.domain.ports.out.*;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.OperationalParameterEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.OperationalParameterR2dbcRepository;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FuelAndBudgetServiceTest {

    final UUID manager = UUID.randomUUID();
    final UUID admin = UUID.randomUUID();
    final UUID company = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();
    final UUID driverId = UUID.randomUUID();
    FakeDb db = new FakeDb();
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);

    private static void assertCode(Throwable e, DomainException expected) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(expected.getBusinessCode(), ((DomainException) e).getBusinessCode());
    }

    @BeforeEach
    void common() {
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.justOrEmpty(inv.<UUID>getArgument(0)));
    }

    @Nested
    @DisplayName("Fuel recharges")
    class Fuel {

        FuelRechargePersistencePort persistence = Reactive.mock(FuelRechargePersistencePort.class);
        VehiclePersistencePort vehicles = Reactive.mock(VehiclePersistencePort.class);
        DriverPersistencePort drivers = Reactive.mock(DriverPersistencePort.class);
        OperationalParameterR2dbcRepository operationalRepo = Reactive.mock(OperationalParameterR2dbcRepository.class);
        ManageExpenseUseCase expenses = Reactive.mock(ManageExpenseUseCase.class);
        OperationNotifier notifications = Reactive.mock(OperationNotifier.class);
        FuelRechargeService service;
        final Map<UUID, FuelRecharge> store = new HashMap<>();
        final OperationalParameterEntity op = new OperationalParameterEntity();

        @BeforeEach
        void setUp() {
            service = new FuelRechargeService(persistence, vehicles, drivers, operationalRepo, expenses,
                    new OperationLookup(db.client, accessScope, com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.disabled()), notifications);
            vehicle(80.0);
            when(drivers.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, fleet, "L", "ACTIVE", null, null, null)));
            when(persistence.save(any())).thenAnswer(inv -> {
                FuelRecharge r = inv.getArgument(0);
                if (r.getId() == null) r.setId(UUID.randomUUID());
                store.put(r.getId(), r);
                return Mono.just(r);
            });
            when(persistence.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(store.get(inv.<UUID>getArgument(0))));
            op.setFuelLevel("50%");
            op.setOdometerReading(new BigDecimal("10000"));
            when(operationalRepo.findByVehicleId(vehicleId)).thenReturn(Mono.just(op));
            when(operationalRepo.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
            db.on("AS n, username", row("n", " ", "username", "jdoe"));
        }

        private void vehicle(Double tank) {
            when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(new Vehicle(vehicleId, fleet, manager, null, null,
                    "LT 1", null, null, null, null, null, "DIESEL", tank, null, null, null, "AVAILABLE", null, null, null,
                    List.of(), null, null, null, null, null)));
        }

        private CreateFuelRechargeCommand cmd(UUID actor, String odometer) {
            return new CreateFuelRechargeCommand(new BigDecimal("40"), new BigDecimal("30000"), 11.5, 3.8,
                    FuelRecharge.StationName.TOTAL, vehicleId, driverId, odometer == null ? null : new BigDecimal(odometer),
                    " Total Bastos ", "/r.jpg", "r.jpg", "image/jpeg", actor);
        }

        @Test
        @DisplayName("A refuel declared offline keeps its own time; a future time is refused")
        void create_withDeclaredTime() {
            CreateFuelRechargeCommand base = cmd(manager, null);
            java.time.LocalDateTime at = java.time.LocalDateTime.now().minusMinutes(40).withNano(0);
            CreateFuelRechargeCommand timed = new CreateFuelRechargeCommand(base.quantity(), base.price(), base.longitude(),
                    base.latitude(), base.stationName(), base.vehicleId(), base.driverId(), base.odometerKm(),
                    base.stationLabel(), base.receiptUrl(), base.receiptName(), base.receiptMime(), base.actorId(), at);
            StepVerifier.create(service.createFuelRecharge(timed))
                    .assertNext(r -> assertEquals(at, r.getRechargeDateTime())).verifyComplete();
            CreateFuelRechargeCommand future = new CreateFuelRechargeCommand(base.quantity(), base.price(), base.longitude(),
                    base.latitude(), base.stationName(), base.vehicleId(), base.driverId(), base.odometerKm(),
                    base.stationLabel(), base.receiptUrl(), base.receiptName(), base.receiptMime(), base.actorId(),
                    java.time.LocalDateTime.now().plusHours(2));
            StepVerifier.create(service.createFuelRecharge(future))
                    .expectErrorSatisfies(e -> assertCode(e, OperationException.fuelDateInFuture())).verify();
        }

        @Test
        @DisplayName("A manager's recharge raises the fuel level, the odometer and creates an approved fuel expense")
        void create_byManager() {
            StepVerifier.create(service.createFuelRecharge(cmd(manager, "10500")))
                    .assertNext(r -> {
                        assertEquals("jdoe", r.getDriverFullName());
                        assertEquals("Total Bastos", r.getStationLabel());
                        assertEquals(manager, r.getCreatedBy());
                    })
                    .verifyComplete();
            assertEquals("100%", op.getFuelLevel());
            assertEquals(new BigDecimal("10500"), op.getOdometerReading());
            verify(expenses).syncAutoExpense(eq(Expense.ExpenseType.FUEL), any(), eq(new BigDecimal("30000")),
                    eq("Carburant : 40 L"), eq(vehicleId), eq(driverId));
            verify(notifications).fuelCreated(any(), eq(manager));
        }

        @Test
        @DisplayName("A driver's own recharge is declared for validation; a lower odometer is ignored")
        void create_byDriver() {
            op.setFuelLevel("FULL");
            StepVerifier.create(service.createFuelRecharge(cmd(driverId, "9000"))).expectNextCount(1).verifyComplete();
            verify(expenses).syncDeclaredAutoExpense(eq(Expense.ExpenseType.FUEL), any(), any(), any(), eq(vehicleId),
                    eq(driverId), eq("/r.jpg"), eq("r.jpg"), eq("image/jpeg"));
            assertEquals(new BigDecimal("10000"), op.getOdometerReading());
            assertEquals("100%", op.getFuelLevel());
        }

        @Test
        @DisplayName("Without tank capacity, only the odometer is updated; nothing without odometer either")
        void create_unknownTank() {
            vehicle(null);
            op.setFuelLevel("abc");
            StepVerifier.create(service.createFuelRecharge(cmd(manager, "12000"))).expectNextCount(1).verifyComplete();
            assertEquals("abc", op.getFuelLevel());
            assertEquals(new BigDecimal("12000"), op.getOdometerReading());
            StepVerifier.create(service.createFuelRecharge(cmd(manager, null))).expectNextCount(1).verifyComplete();
            verify(operationalRepo, times(1)).save(any());
        }

        @Test
        @DisplayName("Unknown vehicle or driver is refused")
        void create_unknown() {
            UUID ghost = UUID.randomUUID();
            StepVerifier.create(service.createFuelRecharge(new CreateFuelRechargeCommand(BigDecimal.ONE, BigDecimal.ONE, null, null,
                            null, vehicleId, ghost, null, null, null, null, null, manager)))
                    .expectErrorSatisfies(e -> assertCode(e, OperationException.driverNotFound(ghost))).verify();
            when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.empty());
            StepVerifier.create(service.createFuelRecharge(cmd(manager, null)))
                    .expectErrorSatisfies(e -> assertCode(e, OperationException.vehicleNotFound(vehicleId))).verify();
        }

        @Test
        @DisplayName("Updating a recharge keeps its details and re-syncs the expense; delete removes the expense first")
        void updateAndDelete() {
            FuelRecharge r = service.createFuelRecharge(cmd(manager, "10500")).block();
            StepVerifier.create(service.update(new UpdateFuelRechargeCommand(r.getId(), new BigDecimal("45"), null, 1.0, 2.0,
                            FuelRecharge.StationName.SHELL, null, new BigDecimal("10600"), "Shell")))
                    .assertNext(u -> {
                        assertEquals(new BigDecimal("45"), u.getQuantity());
                        assertEquals(new BigDecimal("30000"), u.getPrice());
                        assertEquals("r.jpg", u.getReceiptName());
                        assertEquals("Shell", u.getStationLabel());
                    })
                    .verifyComplete();
            StepVerifier.create(service.update(new UpdateFuelRechargeCommand(UUID.randomUUID(), null, null, null, null, null,
                    null, null, null))).expectError(OperationException.class).verify();
            when(persistence.existsById(r.getId())).thenReturn(Mono.just(true));
            when(persistence.existsById(argThat(x -> !r.getId().equals(x)))).thenReturn(Mono.just(false));
            StepVerifier.create(service.delete(r.getId())).verifyComplete();
            verify(expenses).deleteAutoExpenses(r.getId());
            StepVerifier.create(service.delete(UUID.randomUUID())).expectError(OperationException.class).verify();
        }

        @Test
        @DisplayName("Reads and totals")
        void reads() {
            FuelRecharge r = service.createFuelRecharge(cmd(manager, null)).block();
            when(persistence.findAllByManagerId(manager)).thenReturn(Flux.just(r));
            when(persistence.findByVehicleId(vehicleId)).thenReturn(Flux.just(r));
            when(persistence.findByDriverId(driverId)).thenReturn(Flux.just(r));
            when(persistence.findByDateRange(any(), any(), any())).thenReturn(Flux.just(r));
            when(persistence.getTotalCostByVehicleId(vehicleId)).thenReturn(Mono.just(BigDecimal.TEN));
            StepVerifier.create(service.getById(r.getId())).expectNext(r).verifyComplete();
            StepVerifier.create(service.getById(UUID.randomUUID())).expectError(OperationException.class).verify();
            StepVerifier.create(service.getAllByManager(manager)).expectNext(r).verifyComplete();
            StepVerifier.create(service.getByVehicleId(vehicleId)).expectNext(r).verifyComplete();
            StepVerifier.create(service.getByDriverId(driverId)).expectNext(r).verifyComplete();
            StepVerifier.create(service.getByDateRange(null, null, manager)).expectNext(r).verifyComplete();
            StepVerifier.create(service.getTotalQuantityByVehicleId(vehicleId)).expectNext(BigDecimal.ZERO).verifyComplete();
            StepVerifier.create(service.getTotalCostByVehicleId(vehicleId)).expectNext(BigDecimal.TEN).verifyComplete();
        }
    }

    @Nested
    @DisplayName("Budgets and envelopes")
    class Budgets {

        BudgetPersistencePort persistence = Reactive.mock(BudgetPersistencePort.class);
        ExpensePersistencePort expenses = Reactive.mock(ExpensePersistencePort.class);
        CompanyScopeService companyScope = Reactive.mock(CompanyScopeService.class);
        BudgetService service;
        final Map<UUID, Budget> store = new HashMap<>();
        final LocalDate month = LocalDate.now().withDayOfMonth(1);

        @BeforeEach
        void setUp() {
            service = new BudgetService(persistence, expenses, companyScope, db.client, new BudgetJournal(db.client, accessScope));
            when(persistence.save(any())).thenAnswer(inv -> {
                Budget b = inv.getArgument(0);
                if (b.getId() == null) b.setId(UUID.randomUUID());
                store.put(b.getId(), b);
                return Mono.just(b);
            });
            when(persistence.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(store.get(inv.<UUID>getArgument(0))));
            when(persistence.existsByEntityAndMonth(any(), any(), any())).thenReturn(Mono.just(false));
            when(companyScope.isCompanyAdmin(any())).thenReturn(Mono.just(false));
            when(companyScope.isCompanyAdmin(admin)).thenReturn(Mono.just(true));
            when(companyScope.resolveCompanyId(admin)).thenReturn(Mono.just(company));
            db.on("FROM fleet.fleets f WHERE f.id = :e", row("id", fleet, "manager_id", manager, "company_id", company));
            db.on("FROM fleet.vehicles v JOIN fleet.fleets f ON f.id = v.fleet_id WHERE v.id = :e",
                    row("id", fleet, "manager_id", manager, "company_id", company));
            db.on("COALESCE(SUM(b.amount), 0) AS total", row("total", new BigDecimal("300000")));
        }

        private Budget envelope(String amount) {
            Budget b = new Budget(UUID.randomUUID(), Budget.BudgetScope.FLEET, fleet, manager, month, new BigDecimal(amount),
                    BigDecimal.ZERO, null, false, false, null, null, null);
            store.put(b.getId(), b);
            when(persistence.findByEntityAndMonth(Budget.BudgetScope.FLEET, fleet, month)).thenReturn(Mono.just(b));
            return b;
        }

        @Test
        @DisplayName("Past months are closed and only the company admin sets a fleet envelope")
        void create_rules() {
            StepVerifier.create(service.createBudget(new CreateBudgetCommand(Budget.BudgetScope.FLEET, fleet, admin,
                    month.minusMonths(1), new BigDecimal("1000000"), null))).expectErrorSatisfies(e -> assertCode(e, BudgetException.monthClosed())).verify();
            StepVerifier.create(service.createBudget(new CreateBudgetCommand(Budget.BudgetScope.FLEET, fleet, manager,
                    month, new BigDecimal("1000000"), null))).expectErrorSatisfies(e -> assertCode(e, BudgetException.fleetEnvelopeAdminOnly())).verify();
            StepVerifier.create(service.createBudget(new CreateBudgetCommand(Budget.BudgetScope.FLEET, fleet, admin,
                    month, new BigDecimal("100000"), null)))
                    .expectErrorSatisfies(e -> assertCode(e, BudgetException.vehicleBudgetsExceedEnvelope(BigDecimal.ONE, BigDecimal.ONE))).verify();
            db.onRows("FROM fleet.fleets f WHERE f.id = :e", List.of());
            StepVerifier.create(service.createBudget(new CreateBudgetCommand(Budget.BudgetScope.FLEET, fleet, admin,
                    month, new BigDecimal("1000000"), null))).expectErrorSatisfies(e -> assertCode(e, BudgetException.fleetNotFound(fleet))).verify();
        }

        @Test
        @DisplayName("The admin creates the envelope: journaled, attached to the fleet manager and recomputed")
        void create_envelope() {
            when(expenses.getTotalApprovedByFleetAndMonth(eq(fleet), any(), any())).thenReturn(Mono.just(new BigDecimal("850000")));
            StepVerifier.create(service.createBudget(new CreateBudgetCommand(Budget.BudgetScope.FLEET, fleet, admin,
                            month.plusDays(10), new BigDecimal("1000000"), "Q4")))
                    .assertNext(b -> {
                        assertEquals(manager, b.getManagerId());
                        assertEquals(month, b.getBudgetMonth());
                        assertEquals(Budget.AlertLevel.WARNING, b.getAlertLevel());
                    })
                    .verifyComplete();
            assertEquals(admin, db.last("SET created_by").bindings().get("u"));
            assertEquals("THRESHOLD_80", db.last("INSERT INTO fleet.budget_events").bindings().get("type"));
            assertEquals(2, db.count("INSERT INTO fleet.budget_events"));
        }

        @Test
        @DisplayName("A vehicle budget requires the envelope and must fit inside it; duplicates are refused")
        void create_vehicleBudget() {
            StepVerifier.create(service.createBudget(new CreateBudgetCommand(Budget.BudgetScope.VEHICLE, vehicleId, manager,
                    month, new BigDecimal("50000"), null))).expectErrorSatisfies(e -> assertCode(e, BudgetException.fleetEnvelopeRequired())).verify();
            envelope("400000");
            StepVerifier.create(service.createBudget(new CreateBudgetCommand(Budget.BudgetScope.VEHICLE, vehicleId, manager,
                    month, new BigDecimal("150000"), null))).expectError(BudgetException.class).verify();
            StepVerifier.create(service.createBudget(new CreateBudgetCommand(Budget.BudgetScope.VEHICLE, vehicleId, manager,
                    month, new BigDecimal("50000"), null))).assertNext(b -> assertEquals(Budget.BudgetScope.VEHICLE, b.getScope())).verifyComplete();
            when(persistence.existsByEntityAndMonth(Budget.BudgetScope.VEHICLE, vehicleId, month)).thenReturn(Mono.just(true));
            StepVerifier.create(service.createBudget(new CreateBudgetCommand(Budget.BudgetScope.VEHICLE, vehicleId, manager,
                    month, new BigDecimal("50000"), null))).expectError(BudgetException.class).verify();
        }

        @Test
        @DisplayName("Updating an envelope journals the amount change; deleting one with vehicle budgets is refused")
        void updateAndDelete() {
            Budget b = envelope("400000");
            StepVerifier.create(service.update(new UpdateBudgetCommand(b.getId(), new BigDecimal("500000"), "raise"), admin))
                    .assertNext(x -> assertEquals(new BigDecimal("500000"), x.getAmount())).verifyComplete();
            assertEquals("AMOUNT_CHANGED", db.last("INSERT INTO fleet.budget_events").bindings().get("type"));
            assertEquals("raise", b.getNotes());
            StepVerifier.create(service.update(new UpdateBudgetCommand(UUID.randomUUID(), null, null), admin))
                    .expectError(BudgetException.class).verify();
            StepVerifier.create(service.delete(b.getId(), admin))
                    .expectErrorSatisfies(e -> assertCode(e, BudgetException.envelopeHasVehicleBudgets())).verify();
            db.on("COALESCE(SUM(b.amount), 0) AS total", row("total", BigDecimal.ZERO));
            StepVerifier.create(service.delete(b.getId(), admin)).verifyComplete();
            verify(persistence, atLeastOnce()).deleteById(b.getId());
            assertEquals("DELETED", db.last("INSERT INTO fleet.budget_events").bindings().get("type"));
        }

        @Test
        @DisplayName("Recurring envelope: created when missing, aligned when present, refused below allocations")
        void ensureFleetEnvelope() {
            StepVerifier.create(service.ensureFleetEnvelope(fleet)).verifyComplete();
            db.on("SELECT manager_id, monthly_budget", row("manager_id", manager, "monthly_budget", new BigDecimal("1000000")));
            when(persistence.findByEntityAndMonth(Budget.BudgetScope.FLEET, fleet, month)).thenReturn(Mono.empty());
            StepVerifier.create(service.ensureFleetEnvelope(fleet)).verifyComplete();
            assertEquals(1, store.size());
            Budget created = store.values().iterator().next();
            assertEquals(new BigDecimal("1000000"), created.getAmount());
            Budget existing = envelope("800000");
            int budgetsBefore = store.size();
            StepVerifier.create(service.ensureFleetEnvelope(fleet)).verifyComplete();
            assertEquals(new BigDecimal("1000000"), existing.getAmount());
            // Aligning an existing envelope must not also create a second one (unique per fleet and month).
            assertEquals(budgetsBefore, store.size());
            db.on("SELECT manager_id, monthly_budget", row("manager_id", manager, "monthly_budget", new BigDecimal("100000")));
            StepVerifier.create(service.ensureFleetEnvelope(fleet)).expectError(BudgetException.class).verify();
            db.on("SELECT manager_id, monthly_budget", row("manager_id", manager, "monthly_budget", BigDecimal.ZERO));
            StepVerifier.create(service.ensureFleetEnvelope(fleet)).verifyComplete();
        }

        @Test
        @DisplayName("Recalculation follows approved vehicle expenses; reads delegate to persistence")
        void recalcAndReads() {
            Budget v = new Budget(UUID.randomUUID(), Budget.BudgetScope.VEHICLE, vehicleId, manager, month, new BigDecimal("1000"),
                    BigDecimal.ZERO, null, false, false, null, null, null);
            store.put(v.getId(), v);
            when(expenses.getTotalApprovedByVehicleAndMonth(eq(vehicleId), any(), any())).thenReturn(Mono.just(new BigDecimal("1200")));
            when(persistence.findActiveByManagerId(eq(manager), any())).thenReturn(Flux.just(v));
            StepVerifier.create(service.recalculateAllActiveByManager(manager))
                    .assertNext(b -> assertEquals(Budget.AlertLevel.EXCEEDED, b.getAlertLevel())).verifyComplete();
            assertEquals("THRESHOLD_100", db.last("INSERT INTO fleet.budget_events").bindings().get("type"));
            StepVerifier.create(service.recalculateConsumed(UUID.randomUUID())).expectError(BudgetException.class).verify();
            when(persistence.findAllByManagerId(manager)).thenReturn(Flux.just(v));
            when(persistence.findByFleetId(fleet)).thenReturn(Flux.just(v));
            when(persistence.findByVehicleId(vehicleId)).thenReturn(Flux.just(v));
            when(persistence.findByEntityAndMonth(Budget.BudgetScope.VEHICLE, vehicleId, month)).thenReturn(Mono.just(v));
            db.on("SELECT b.id FROM fleet.budgets b", row("id", v.getId()));
            StepVerifier.create(service.getById(v.getId())).expectNext(v).verifyComplete();
            StepVerifier.create(service.getById(UUID.randomUUID())).expectError(BudgetException.class).verify();
            StepVerifier.create(service.getAllByManager(manager)).expectNext(v).verifyComplete();
            StepVerifier.create(service.getByFleet(fleet)).expectNext(v).verifyComplete();
            StepVerifier.create(service.getByVehicle(vehicleId)).expectNext(v).verifyComplete();
            StepVerifier.create(service.getCurrentBudget(Budget.BudgetScope.VEHICLE, vehicleId)).expectNext(v).verifyComplete();
            StepVerifier.create(service.getBudgetForMonth(Budget.BudgetScope.VEHICLE, vehicleId, month.plusDays(3))).expectNext(v).verifyComplete();
            StepVerifier.create(service.getAllByCompany(company, null)).expectNext(v).verifyComplete();
        }
    }
}
