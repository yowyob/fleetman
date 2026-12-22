package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.BudgetException;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.Budget;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.Expense;
import com.yowyob.fleet.domain.model.Vehicle;
import com.yowyob.fleet.domain.ports.in.ManageExpenseUseCase.*;
import com.yowyob.fleet.domain.ports.out.*;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ExpenseServiceTest {

    ExpensePersistencePort expenses = Reactive.mock(ExpensePersistencePort.class);
    VehiclePersistencePort vehicles = Reactive.mock(VehiclePersistencePort.class);
    DriverPersistencePort drivers = Reactive.mock(DriverPersistencePort.class);
    BudgetPersistencePort budgets = Reactive.mock(BudgetPersistencePort.class);
    CompanyScopeService companyScope = Reactive.mock(CompanyScopeService.class);
    BudgetJournal journal = Reactive.mock(BudgetJournal.class);
    OperationNotifier notifications = Reactive.mock(OperationNotifier.class);
    FakeDb db = new FakeDb();
    ExpenseService service;

    final Map<UUID, Expense> store = new HashMap<>();
    final UUID manager = UUID.randomUUID();
    final UUID admin = UUID.randomUUID();
    final UUID company = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();
    final UUID driverId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new ExpenseService(expenses, vehicles, drivers, budgets, companyScope, journal, db.client, notifications);
        when(expenses.save(any())).thenAnswer(inv -> {
            Expense e = inv.getArgument(0);
            if (e.getId() == null) e.setId(UUID.randomUUID());
            store.put(e.getId(), e);
            return Mono.just(e);
        });
        when(expenses.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(store.get(inv.<UUID>getArgument(0))));
        when(budgets.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(companyScope.isCompanyAdmin(any())).thenReturn(Mono.just(false));
        when(vehicles.getLocalDataById(vehicleId)).thenReturn(Mono.just(new Vehicle(vehicleId, fleet, manager, null, null,
                "LT 1", null, null, null, null, null, null, null, null, null, null, "AVAILABLE", null, null, null,
                List.of(), null, null, null, null, null)));
        db.on("SELECT manager_id FROM fleet.fleets", row("manager_id", manager));
        db.on("AS n FROM fleet.users", row("n", "John Doe"));
        db.on("expense_approval_threshold", row("t", new BigDecimal("50000")));
        db.on("AS staff", row("staff", false));
        db.on("SELECT company_id FROM fleet.fleets", row("company_id", company));
    }

    private CreateManualExpenseCommand manual(Expense.ExpenseType type, String amount, String desc, UUID createdBy, UUID driver) {
        return new CreateManualExpenseCommand(type, new BigDecimal(amount), desc, null, vehicleId, driver, createdBy,
                "/r.pdf", "r.pdf", "application/pdf");
    }

    private Expense pending(String amount, UUID createdBy, boolean receipt) {
        Expense e = new Expense(UUID.randomUUID(), Expense.ExpenseType.TOLL, new BigDecimal(amount), "toll",
                LocalDateTime.now(), Expense.SourceType.MANUAL, null, vehicleId, "LT 1", fleet, manager, driverId, null, null);
        e.setCreatedBy(createdBy);
        if (receipt) e.attachReceipt("/r", "r", "image/png");
        store.put(e.getId(), e);
        return e;
    }

    private Budget budget(Budget.BudgetScope scope, UUID entity, String amount) {
        return new Budget(UUID.randomUUID(), scope, entity, manager, LocalDate.now(), new BigDecimal(amount),
                BigDecimal.ZERO, null, false, false, null, null, null);
    }

    private static void assertCode(Throwable e, String code) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(code, ((DomainException) e).getBusinessCode());
    }

    private static String code(BudgetException e) {
        return e.getBusinessCode();
    }

    // ── Manual creation ────────────────────────────────────────────────

    @Test
    @DisplayName("Manual expenses refuse future dates, automatic types and OTHER without description")
    void manual_validation() {
        CreateManualExpenseCommand future = new CreateManualExpenseCommand(Expense.ExpenseType.TOLL, BigDecimal.TEN, null,
                LocalDateTime.now().plusDays(1), vehicleId, null, manager, null, null, null);
        StepVerifier.create(service.createManualExpense(future)).expectErrorSatisfies(e -> assertCode(e, code(BudgetException.futureExpenseDate()))).verify();
        StepVerifier.create(service.createManualExpense(manual(Expense.ExpenseType.FUEL, "10", null, manager, null)))
                .expectErrorSatisfies(e -> assertCode(e, code(BudgetException.automaticTypeNotManual()))).verify();
        StepVerifier.create(service.createManualExpense(manual(Expense.ExpenseType.OTHER, "10", " ", manager, null)))
                .expectErrorSatisfies(e -> assertCode(e, code(BudgetException.descriptionRequired()))).verify();
        StepVerifier.create(service.createManualExpense(new CreateManualExpenseCommand(Expense.ExpenseType.TOLL, BigDecimal.TEN,
                        null, null, UUID.randomUUID(), null, manager, null, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, code(BudgetException.vehicleNotFound(vehicleId))))
                .verify();
    }

    @Test
    @DisplayName("A driver declares his own expense; it stays at manager level below the threshold")
    void manual_byDriver() {
        when(drivers.findById(driverId)).thenReturn(Mono.just(new Driver(driverId, fleet, "L", "ACTIVE", null, null, null)));
        StepVerifier.create(service.createManualExpense(manual(Expense.ExpenseType.TOLL, "2500", null, driverId, null)))
                .assertNext(e -> {
                    assertEquals(driverId, e.getDriverId());
                    assertEquals("John Doe", e.getDriverFullName());
                    assertEquals(manager, e.getManagerId());
                    assertEquals(Expense.ApprovalLevel.MANAGER, e.getApprovalLevel());
                    assertEquals(Expense.ExpenseStatus.PENDING, e.getStatus());
                    assertTrue(e.hasReceipt());
                })
                .verifyComplete();
        verify(notifications).expenseCreated(any(), eq(driverId));
    }

    @Test
    @DisplayName("An expense entered by a manager, above the threshold or over budget goes to the admin")
    void manual_escalation() {
        db.on("AS staff", row("staff", true));
        Budget fleetBudget = budget(Budget.BudgetScope.FLEET, fleet, "100000");
        when(budgets.findByEntityAndMonth(eq(Budget.BudgetScope.FLEET), eq(fleet), any())).thenReturn(Mono.just(fleetBudget));
        when(expenses.getTotalApprovedByFleetAndMonth(eq(fleet), any(), any())).thenReturn(Mono.just(new BigDecimal("95000")));
        StepVerifier.create(service.createManualExpense(manual(Expense.ExpenseType.FINE, "60000", null, manager, null)))
                .assertNext(e -> {
                    assertEquals(Expense.ApprovalLevel.ADMIN, e.getApprovalLevel());
                    assertTrue(e.isOverBudget());
                    assertNull(e.getDriverId());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("The named driver must exist and belong to the vehicle's fleet; the fleet must exist")
    void manual_driverChecks() {
        UUID other = UUID.randomUUID();
        StepVerifier.create(service.createManualExpense(manual(Expense.ExpenseType.TOLL, "10", null, manager, other)))
                .expectErrorSatisfies(e -> assertCode(e, code(BudgetException.driverNotFound(other)))).verify();
        when(drivers.findById(other)).thenReturn(Mono.just(new Driver(other, UUID.randomUUID(), "L", "ACTIVE", null, null, null)));
        StepVerifier.create(service.createManualExpense(manual(Expense.ExpenseType.TOLL, "10", null, manager, other)))
                .expectErrorSatisfies(e -> assertCode(e, code(BudgetException.driverNotInVehicleFleet()))).verify();
        db.onRows("SELECT manager_id FROM fleet.fleets", List.of());
        StepVerifier.create(service.createManualExpense(manual(Expense.ExpenseType.TOLL, "10", null, manager, null)))
                .expectErrorSatisfies(e -> assertCode(e, code(BudgetException.fleetNotFound(fleet)))).verify();
    }

    // ── Incident costs and receipts ────────────────────────────────────

    @Test
    @DisplayName("Incident costs need an amount and a receipt; a fine becomes a FINE expense")
    void incidentCost() {
        StepVerifier.create(service.createIncidentCost(new IncidentCostCommand(null, vehicleId, null, "REPAIR", BigDecimal.ZERO,
                null, "/r", null, null, manager))).expectErrorSatisfies(e -> assertCode(e, code(BudgetException.expenseAmountRequired()))).verify();
        StepVerifier.create(service.createIncidentCost(new IncidentCostCommand(null, vehicleId, null, "REPAIR", BigDecimal.TEN,
                null, " ", null, null, manager))).expectErrorSatisfies(e -> assertCode(e, code(BudgetException.receiptRequired()))).verify();
        UUID incident = UUID.randomUUID();
        StepVerifier.create(service.createIncidentCost(new IncidentCostCommand(incident, vehicleId, driverId, "FINE",
                        new BigDecimal("25000"), " speeding ", "/r", "r", "image/png", manager)))
                .assertNext(e -> {
                    assertEquals(Expense.ExpenseType.FINE, e.getExpenseType());
                    assertEquals("Incident : Amende · speeding", e.getDescription());
                    assertEquals(incident, e.getSourceId());
                })
                .verifyComplete();
        StepVerifier.create(service.createIncidentCost(new IncidentCostCommand(incident, vehicleId, null, "TOWING",
                        new BigDecimal("5000"), null, "/r", "r", "image/png", manager)))
                .assertNext(e -> assertEquals(Expense.ExpenseType.INCIDENT, e.getExpenseType()))
                .verifyComplete();
    }

    @Test
    @DisplayName("A receipt can only be attached to a pending manual expense")
    void attachReceipt() {
        StepVerifier.create(service.attachReceipt(UUID.randomUUID(), " ", null, null)).expectError(BudgetException.class).verify();
        StepVerifier.create(service.attachReceipt(UUID.randomUUID(), "/r", null, null)).expectError(BudgetException.class).verify();
        Expense e = pending("100", driverId, false);
        StepVerifier.create(service.attachReceipt(e.getId(), "/r2", "n", "m")).assertNext(x -> assertTrue(x.hasReceipt())).verifyComplete();
        e.approve(manager);
        StepVerifier.create(service.attachReceipt(e.getId(), "/r3", "n", "m"))
                .expectErrorSatisfies(x -> assertCode(x, code(BudgetException.expenseNotEditable(e.getId())))).verify();
    }

    // ── Auto expenses ──────────────────────────────────────────────────

    @Test
    @DisplayName("Auto expenses ignore non positive amounts, are approved and refresh the month budgets")
    void autoExpense() {
        StepVerifier.create(service.createAutoExpense(Expense.ExpenseType.FUEL, BigDecimal.ZERO, "x", null, vehicleId,
                "LT 1", fleet, manager, null, null)).verifyComplete();
        Budget fleetBudget = budget(Budget.BudgetScope.FLEET, fleet, "100000");
        Budget vehicleBudget = budget(Budget.BudgetScope.VEHICLE, vehicleId, "10000");
        when(budgets.findByEntityAndMonth(eq(Budget.BudgetScope.FLEET), eq(fleet), any())).thenReturn(Mono.just(fleetBudget));
        when(budgets.findByEntityAndMonth(eq(Budget.BudgetScope.VEHICLE), eq(vehicleId), any())).thenReturn(Mono.just(vehicleBudget));
        when(expenses.getTotalApprovedByFleetAndMonth(eq(fleet), any(), any())).thenReturn(Mono.just(new BigDecimal("85000")));
        when(expenses.getTotalApprovedByVehicleAndMonth(eq(vehicleId), any(), any())).thenReturn(Mono.just(new BigDecimal("12000")));
        StepVerifier.create(service.createAutoExpense(Expense.ExpenseType.FUEL, new BigDecimal("30000"), "Fuel", UUID.randomUUID(),
                        vehicleId, "LT 1", fleet, manager, null, null))
                .assertNext(e -> assertEquals(Expense.ExpenseStatus.APPROVED, e.getStatus()))
                .verifyComplete();
        assertEquals(Budget.AlertLevel.WARNING, fleetBudget.getAlertLevel());
        assertEquals(Budget.AlertLevel.EXCEEDED, vehicleBudget.getAlertLevel());
        verify(journal, times(2)).recordLevelChange(any(), eq(Budget.AlertLevel.NORMAL), isNull());
    }

    @Test
    @DisplayName("Syncing an auto expense creates, updates or deletes it to follow its source")
    void syncAuto() {
        UUID source = UUID.randomUUID();
        // create
        StepVerifier.create(service.syncAutoExpense(Expense.ExpenseType.MAINTENANCE, source, new BigDecimal("40000"), "Oil", vehicleId, null))
                .verifyComplete();
        Expense created = store.values().iterator().next();
        assertEquals(Expense.SourceType.AUTO, created.getSourceType());
        when(expenses.findBySourceId(source)).thenReturn(Flux.just(created));
        // unchanged
        StepVerifier.create(service.syncAutoExpense(Expense.ExpenseType.MAINTENANCE, source, new BigDecimal("40000"), "Oil", vehicleId, null))
                .verifyComplete();
        // update
        StepVerifier.create(service.syncAutoExpense(Expense.ExpenseType.MAINTENANCE, source, new BigDecimal("45000"), "Oil", vehicleId, null))
                .verifyComplete();
        assertEquals(new BigDecimal("45000"), created.getAmount());
        // delete
        StepVerifier.create(service.syncAutoExpense(Expense.ExpenseType.MAINTENANCE, source, BigDecimal.ZERO, "Oil", vehicleId, null))
                .verifyComplete();
        verify(expenses).deleteById(created.getId());
        // nothing to do without existing expense and amount
        when(expenses.findBySourceId(source)).thenReturn(Flux.empty());
        StepVerifier.create(service.syncAutoExpense(Expense.ExpenseType.MAINTENANCE, source, null, "Oil", vehicleId, null))
                .verifyComplete();
        StepVerifier.create(service.deleteAutoExpenses(source)).verifyComplete();
    }

    @Test
    @DisplayName("A cost declared by a driver becomes an auto expense awaiting validation")
    void syncDeclared() {
        UUID source = UUID.randomUUID();
        StepVerifier.create(service.syncDeclaredAutoExpense(Expense.ExpenseType.FUEL, source, new BigDecimal("15000"), "Fuel",
                vehicleId, driverId, "/r", "r", "image/png")).verifyComplete();
        Expense e = store.values().iterator().next();
        assertEquals(Expense.ExpenseStatus.PENDING, e.getStatus());
        assertEquals(driverId, e.getCreatedBy());
        assertTrue(e.hasReceipt());
        verify(notifications).expenseCreated(any(), eq(driverId));
        when(expenses.findBySourceId(source)).thenReturn(Flux.just(e));
        StepVerifier.create(service.syncDeclaredAutoExpense(Expense.ExpenseType.FUEL, source, new BigDecimal("16000"), "Fuel",
                vehicleId, driverId, null, null, null)).verifyComplete();
        StepVerifier.create(service.syncDeclaredAutoExpense(Expense.ExpenseType.FUEL, source, null, "Fuel",
                vehicleId, driverId, null, null, null)).verifyComplete();
    }

    @Test
    @DisplayName("Trip link: manual command, refuel during a trip and incident case trip")
    void tripLink() {
        UUID trip = UUID.randomUUID();
        StepVerifier.create(service.createManualExpense(new CreateManualExpenseCommand(Expense.ExpenseType.PARKING,
                        new BigDecimal("500"), "Parking", null, vehicleId, null, manager, "/r", "r", "image/png", trip)))
                .assertNext(e -> {
                    assertEquals(trip, e.getTripId());
                    assertEquals(Expense.ExpenseType.PARKING, e.getExpenseType());
                })
                .verifyComplete();
        db.on("FROM fleet.fuel_recharges r", row("trip_id", trip));
        UUID recharge = UUID.randomUUID();
        StepVerifier.create(service.syncDeclaredAutoExpense(Expense.ExpenseType.FUEL, recharge, new BigDecimal("15000"), "Fuel",
                vehicleId, driverId, null, null, null)).verifyComplete();
        assertTrue(store.values().stream().anyMatch(e -> recharge.equals(e.getSourceId()) && trip.equals(e.getTripId())));
        db.on("FROM fleet.incident_cases", row("trip_id", trip));
        StepVerifier.create(service.createIncidentCost(new IncidentCostCommand(UUID.randomUUID(), vehicleId, null, "TOWING",
                        new BigDecimal("5000"), null, "/r", "r", "image/png", manager)))
                .assertNext(e -> assertEquals(trip, e.getTripId()))
                .verifyComplete();
    }

    // ── Reads and aggregates ───────────────────────────────────────────

    @Test
    @DisplayName("Reads delegate to persistence; a reversed date range is refused; totals default to zero")
    void reads() {
        Expense e = pending("100", driverId, true);
        when(expenses.findAllByManagerId(manager)).thenReturn(Flux.just(e));
        when(expenses.findByFleetId(fleet)).thenReturn(Flux.just(e));
        when(expenses.findByVehicleId(vehicleId)).thenReturn(Flux.just(e));
        when(expenses.findByDriverId(driverId)).thenReturn(Flux.just(e));
        when(expenses.findByTypeAndManagerId(Expense.ExpenseType.TOLL, manager)).thenReturn(Flux.just(e));
        when(expenses.findByStatusAndManagerId(Expense.ExpenseStatus.PENDING, manager)).thenReturn(Flux.just(e));
        when(expenses.findByDateRange(any(), any(), eq(manager))).thenReturn(Flux.just(e));
        db.on("SELECT e.id FROM fleet.expenses", row("id", e.getId()));
        StepVerifier.create(service.getById(e.getId())).expectNext(e).verifyComplete();
        StepVerifier.create(service.getById(UUID.randomUUID())).expectError(BudgetException.class).verify();
        StepVerifier.create(service.getAllByManager(manager)).expectNext(e).verifyComplete();
        StepVerifier.create(service.getAllByCompany(company)).expectNext(e).verifyComplete();
        StepVerifier.create(service.getByFleet(fleet)).expectNext(e).verifyComplete();
        StepVerifier.create(service.getByVehicle(vehicleId)).expectNext(e).verifyComplete();
        StepVerifier.create(service.getByVehicle(UUID.randomUUID())).expectError(BudgetException.class).verify();
        StepVerifier.create(service.getByDriver(driverId)).expectNext(e).verifyComplete();
        StepVerifier.create(service.getByType(Expense.ExpenseType.TOLL, manager)).expectNext(e).verifyComplete();
        StepVerifier.create(service.getByStatus(Expense.ExpenseStatus.PENDING, manager)).expectNext(e).verifyComplete();
        StepVerifier.create(service.getPendingExpenses(manager)).expectNext(e).verifyComplete();
        StepVerifier.create(service.getByDateRange(LocalDateTime.now(), LocalDateTime.now().minusDays(1), manager))
                .expectErrorSatisfies(x -> assertCode(x, code(BudgetException.invalidDateRange()))).verify();
        StepVerifier.create(service.getByDateRange(LocalDateTime.now().minusDays(1), LocalDateTime.now(), manager)).expectNext(e).verifyComplete();
        StepVerifier.create(service.getTotalApprovedByVehicle(vehicleId)).expectNext(BigDecimal.ZERO).verifyComplete();
        StepVerifier.create(service.getTotalApprovedByFleet(fleet)).expectNext(BigDecimal.ZERO).verifyComplete();
    }

    @Test
    @DisplayName("Summary sums approved expenses per type")
    void summary() {
        Expense fuel = new Expense(UUID.randomUUID(), Expense.ExpenseType.FUEL, new BigDecimal("100"), null, null,
                Expense.SourceType.AUTO, null, vehicleId, null, fleet, manager, null, null, null);
        Expense toll = pending("50", driverId, true);
        toll.approve(manager);
        Expense pendingFine = new Expense(UUID.randomUUID(), Expense.ExpenseType.FINE, new BigDecimal("999"), null, null,
                null, null, vehicleId, null, fleet, manager, null, null, null);
        when(expenses.findAllByManagerId(manager)).thenReturn(Flux.just(fuel, toll, pendingFine));
        StepVerifier.create(service.getSummaryByManager(manager))
                .assertNext(s -> {
                    assertEquals(new BigDecimal("100"), s.fuel());
                    assertEquals(new BigDecimal("50"), s.toll());
                    assertEquals(new BigDecimal("150"), s.total());
                    assertEquals(2L, s.count());
                })
                .verifyComplete();
    }

    // ── Validation ─────────────────────────────────────────────────────

    @Test
    @DisplayName("Approval refuses processed expenses, missing receipts and self approval")
    void approve_guards() {
        StepVerifier.create(service.approve(UUID.randomUUID(), manager)).expectError(BudgetException.class).verify();
        Expense noReceipt = pending("100", driverId, false);
        StepVerifier.create(service.approve(noReceipt.getId(), manager))
                .expectErrorSatisfies(e -> assertCode(e, code(BudgetException.receiptRequired()))).verify();
        Expense own = pending("100", manager, true);
        StepVerifier.create(service.approve(own.getId(), manager))
                .expectErrorSatisfies(e -> assertCode(e, code(BudgetException.selfApproval()))).verify();
        Expense done = pending("100", driverId, true);
        done.approve(admin);
        StepVerifier.create(service.approve(done.getId(), manager))
                .expectErrorSatisfies(e -> assertCode(e, code(BudgetException.expenseAlreadyValidated(done.getId())))).verify();
    }

    @Test
    @DisplayName("A manager approves a small expense: budgets are refreshed and the decision notified")
    void approve_byManager() {
        Expense e = pending("1000", driverId, true);
        StepVerifier.create(service.approve(e.getId(), manager))
                .assertNext(x -> assertEquals(Expense.ExpenseStatus.APPROVED, x.getStatus()))
                .verifyComplete();
        verify(notifications).expenseDecided(any(), eq(manager));
    }

    @Test
    @DisplayName("An expense above the threshold is escalated to the admin when a manager tries to approve it")
    void approve_escalated() {
        Expense e = pending("90000", driverId, true);
        StepVerifier.create(service.approve(e.getId(), manager))
                .expectErrorSatisfies(x -> assertCode(x, code(BudgetException.adminApprovalRequired("x")))).verify();
        assertEquals(Expense.ApprovalLevel.ADMIN, e.getApprovalLevel());
        assertEquals(Expense.ExpenseStatus.PENDING, e.getStatus());
        verify(notifications).expenseEscalated(any(), eq(manager), contains("seuil"));
    }

    @Test
    @DisplayName("The company admin approves an admin-level expense and the incident cost is synced")
    void approve_byAdmin() {
        Expense e = new Expense(UUID.randomUUID(), Expense.ExpenseType.INCIDENT, new BigDecimal("90000"), "repair",
                LocalDateTime.now(), Expense.SourceType.MANUAL, UUID.randomUUID(), vehicleId, "LT 1", fleet, manager, null, null, null);
        e.attachReceipt("/r", "r", "m");
        store.put(e.getId(), e);
        when(companyScope.isCompanyAdmin(admin)).thenReturn(Mono.just(true));
        when(companyScope.resolveCompanyId(admin)).thenReturn(Mono.just(company));
        StepVerifier.create(service.approve(e.getId(), admin))
                .assertNext(x -> assertEquals(Expense.ExpenseStatus.APPROVED, x.getStatus()))
                .verifyComplete();
        assertTrue(db.ran("UPDATE fleet.incidents i SET cost"));
    }

    @Test
    @DisplayName("Rejection needs a reason, no self rejection and admin rights for admin-level expenses")
    void reject() {
        Expense e = pending("1000", driverId, true);
        StepVerifier.create(service.reject(new ValidateExpenseCommand(e.getId(), manager, " ")))
                .expectErrorSatisfies(x -> assertCode(x, code(BudgetException.rejectionReasonRequired()))).verify();
        StepVerifier.create(service.reject(new ValidateExpenseCommand(e.getId(), driverId, "x")))
                .expectErrorSatisfies(x -> assertCode(x, code(BudgetException.selfApproval()))).verify();
        e.setApprovalLevel(Expense.ApprovalLevel.ADMIN);
        StepVerifier.create(service.reject(new ValidateExpenseCommand(e.getId(), manager, "x")))
                .expectError(BudgetException.class).verify();
        e.setApprovalLevel(Expense.ApprovalLevel.MANAGER);
        StepVerifier.create(service.reject(new ValidateExpenseCommand(e.getId(), manager, "no receipt")))
                .assertNext(x -> assertEquals(Expense.ExpenseStatus.REJECTED, x.getStatus())).verifyComplete();
        StepVerifier.create(service.reject(new ValidateExpenseCommand(e.getId(), manager, "again")))
                .expectError(BudgetException.class).verify();
        StepVerifier.create(service.reject(new ValidateExpenseCommand(UUID.randomUUID(), manager, "x")))
                .expectError(BudgetException.class).verify();
    }

    // ── Update and delete ──────────────────────────────────────────────

    @Test
    @DisplayName("Only a pending manual expense can be updated; the approval level is re-evaluated")
    void update() {
        Expense e = pending("1000", driverId, true);
        StepVerifier.create(service.update(new UpdateExpenseCommand(e.getId(), new BigDecimal("70000"), "new")))
                .assertNext(x -> {
                    assertEquals(new BigDecimal("70000"), x.getAmount());
                    assertEquals("new", x.getDescription());
                    assertEquals(Expense.ApprovalLevel.ADMIN, x.getApprovalLevel());
                })
                .verifyComplete();
        e.approve(manager);
        StepVerifier.create(service.update(new UpdateExpenseCommand(e.getId(), null, null))).expectError(BudgetException.class).verify();
        StepVerifier.create(service.update(new UpdateExpenseCommand(UUID.randomUUID(), null, null))).expectError(BudgetException.class).verify();
    }

    @Test
    @DisplayName("Auto and approved expenses cannot be deleted; a pending manual one can")
    void delete() {
        Expense auto = new Expense(UUID.randomUUID(), Expense.ExpenseType.FUEL, BigDecimal.TEN, null, null,
                Expense.SourceType.AUTO, null, vehicleId, null, fleet, manager, null, null, null);
        store.put(auto.getId(), auto);
        StepVerifier.create(service.delete(auto.getId())).expectErrorSatisfies(x -> assertCode(x, code(BudgetException.expenseDeleteForbidden(auto.getId())))).verify();
        Expense approved = pending("10", driverId, true);
        approved.approve(manager);
        StepVerifier.create(service.delete(approved.getId())).expectErrorSatisfies(x -> assertCode(x, code(BudgetException.approvedNotDeletable()))).verify();
        Expense p = pending("10", driverId, true);
        StepVerifier.create(service.delete(p.getId())).verifyComplete();
        verify(expenses).deleteById(p.getId());
        StepVerifier.create(service.delete(UUID.randomUUID())).expectError(BudgetException.class).verify();
    }
}
