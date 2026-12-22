package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.Assignment;
import com.yowyob.fleet.domain.model.Budget;
import com.yowyob.fleet.domain.model.MaintenanceAlert;
import com.yowyob.fleet.domain.model.MaintenancePlan;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.AssignmentEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.BudgetEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.MaintenanceAlertEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.AssignmentR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.BudgetR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.MaintenanceAlertR2dbcRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BudgetAlertAssignmentPersistenceAdapterTest {

    private final UUID manager = UUID.randomUUID();
    private final UUID fleet = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();
    private final LocalDate month = LocalDate.of(2026, 11, 17);

    // ── Budgets ───────────────────────────────────────────────────────────

    private final BudgetR2dbcRepository budgets = mock(BudgetR2dbcRepository.class);
    private final BudgetPersistenceAdapter budgetAdapter = new BudgetPersistenceAdapter(budgets);

    private BudgetEntity budgetEntity(String scope, String level) {
        BudgetEntity e = new BudgetEntity();
        e.setId(UUID.randomUUID());
        e.setScope(scope);
        e.setEntityId(fleet);
        e.setManagerId(manager);
        e.setBudgetMonth(month.withDayOfMonth(1));
        e.setAmount(new BigDecimal("1000"));
        e.setConsumed(BigDecimal.ZERO);
        e.setAlertLevel(level);
        e.setAlert80Sent(true);
        return e;
    }

    @Test
    void budget_saveAndUnknownEnumsFallBack() {
        when(budgets.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        Budget b = new Budget(null, Budget.BudgetScope.VEHICLE, vehicle, manager, month, new BigDecimal("500"),
                BigDecimal.ZERO, null, false, false, "note", null, null);
        StepVerifier.create(budgetAdapter.save(b))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals(Budget.BudgetScope.VEHICLE, out.getScope());
                    assertEquals(LocalDate.of(2026, 11, 1), out.getBudgetMonth());
                })
                .verifyComplete();
        ArgumentCaptor<BudgetEntity> c = ArgumentCaptor.forClass(BudgetEntity.class);
        verify(budgets).save(c.capture());
        assertTrue(c.getValue().isNew());

        UUID id = UUID.randomUUID();
        when(budgets.findById(id)).thenReturn(Mono.just(budgetEntity("COMPANY", "CRITICAL")));
        StepVerifier.create(budgetAdapter.findById(id))
                .assertNext(out -> {
                    assertEquals(Budget.BudgetScope.FLEET, out.getScope());
                    assertTrue(out.isAlert80Sent());
                })
                .verifyComplete();
    }

    @Test
    void budget_queriesNormalizeToFirstOfMonth() {
        BudgetEntity e = budgetEntity("FLEET", "WARNING");
        LocalDate first = LocalDate.of(2026, 11, 1);
        when(budgets.findAll()).thenReturn(Flux.just(e));
        when(budgets.findAllByManagerId(manager)).thenReturn(Flux.just(e));
        when(budgets.findByFleetId(fleet)).thenReturn(Flux.just(e));
        when(budgets.findByVehicleId(vehicle)).thenReturn(Flux.just(e));
        when(budgets.findByEntityAndMonth("FLEET", fleet, first)).thenReturn(Mono.just(e));
        when(budgets.existsByEntityAndMonth("FLEET", fleet, first)).thenReturn(Mono.just(true));
        when(budgets.findActiveByManagerId(manager, first)).thenReturn(Flux.just(e));
        when(budgets.existsById(e.getId())).thenReturn(Mono.just(true));
        when(budgets.deleteById(e.getId())).thenReturn(Mono.empty());
        for (Flux<Budget> f : List.of(budgetAdapter.findAll(), budgetAdapter.findAllByManagerId(manager),
                budgetAdapter.findByFleetId(fleet), budgetAdapter.findByVehicleId(vehicle),
                budgetAdapter.findActiveByManagerId(manager, month))) {
            StepVerifier.create(f).expectNextCount(1).verifyComplete();
        }
        StepVerifier.create(budgetAdapter.findByEntityAndMonth(Budget.BudgetScope.FLEET, fleet, month)).expectNextCount(1).verifyComplete();
        StepVerifier.create(budgetAdapter.existsByEntityAndMonth(Budget.BudgetScope.FLEET, fleet, month)).expectNext(true).verifyComplete();
        StepVerifier.create(budgetAdapter.existsById(e.getId())).expectNext(true).verifyComplete();
        StepVerifier.create(budgetAdapter.deleteById(e.getId())).verifyComplete();
    }

    // ── Maintenance alerts ────────────────────────────────────────────────

    private final MaintenanceAlertR2dbcRepository alerts = mock(MaintenanceAlertR2dbcRepository.class);
    private final MaintenanceAlertPersistenceAdapter alertAdapter = new MaintenanceAlertPersistenceAdapter(alerts);

    private MaintenanceAlertEntity alertEntity(String type, String status, String trigger) {
        MaintenanceAlertEntity e = new MaintenanceAlertEntity();
        e.setId(UUID.randomUUID());
        e.setPlanId(UUID.randomUUID());
        e.setVehicleId(vehicle);
        e.setMaintenanceType(type);
        e.setStatus(status);
        e.setTriggerType(trigger);
        e.setKmRemaining(-50f);
        e.setDaysRemaining(3);
        return e;
    }

    @Test
    void alert_saveDefaultsTimestampsAndStatus() {
        when(alerts.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        MaintenanceAlert a = new MaintenanceAlert(null, UUID.randomUUID(), MaintenancePlan.MaintenanceType.OIL_CHANGE, vehicle,
                "LT-1", fleet, manager, MaintenanceAlert.AlertStatus.DUE, MaintenanceAlert.TriggerType.MILEAGE,
                1000f, 6000f, 6000f, 0f, null, null, null, null, null, null, null);
        StepVerifier.create(alertAdapter.save(a))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals(MaintenanceAlert.AlertStatus.DUE, out.getStatus());
                    assertEquals(MaintenancePlan.MaintenanceType.OIL_CHANGE, out.getMaintenanceType());
                    assertNotNull(out.getCreatedAt());
                })
                .verifyComplete();
    }

    @Test
    void alert_unknownEnumsFallBackAndQueriesDelegate() {
        MaintenanceAlertEntity weird = alertEntity("TURBO", "SNOOZED", "GPS");
        MaintenanceAlertEntity ok = alertEntity("OIL_CHANGE", "OVERDUE", "BOTH");
        when(alerts.findById(weird.getId())).thenReturn(Mono.just(weird));
        StepVerifier.create(alertAdapter.findById(weird.getId()))
                .assertNext(a -> {
                    assertEquals(MaintenancePlan.MaintenanceType.OTHER, a.getMaintenanceType());
                    assertEquals(MaintenanceAlert.AlertStatus.UPCOMING, a.getStatus());
                    assertEquals(MaintenanceAlert.TriggerType.DATE, a.getTriggerType());
                })
                .verifyComplete();
        when(alerts.findAll()).thenReturn(Flux.just(ok));
        when(alerts.findActiveByManagerId(manager)).thenReturn(Flux.just(ok));
        when(alerts.findUrgentByManagerId(manager)).thenReturn(Flux.just(ok));
        when(alerts.findByVehicleId(vehicle)).thenReturn(Flux.just(ok));
        when(alerts.findActiveByFleetId(fleet)).thenReturn(Flux.just(ok));
        when(alerts.findActiveByVehicleAndType(vehicle, "OIL_CHANGE")).thenReturn(Mono.just(ok));
        when(alerts.existsById(ok.getId())).thenReturn(Mono.just(true));
        when(alerts.deleteById(ok.getId())).thenReturn(Mono.empty());
        for (Flux<MaintenanceAlert> f : List.of(alertAdapter.findAll(), alertAdapter.findActiveByManagerId(manager),
                alertAdapter.findUrgentByManagerId(manager), alertAdapter.findByVehicleId(vehicle), alertAdapter.findActiveByFleetId(fleet))) {
            StepVerifier.create(f).assertNext(a -> assertEquals(MaintenanceAlert.AlertStatus.OVERDUE, a.getStatus())).verifyComplete();
        }
        StepVerifier.create(alertAdapter.findActiveByVehicleAndType(vehicle, "OIL_CHANGE")).expectNextCount(1).verifyComplete();
        StepVerifier.create(alertAdapter.existsById(ok.getId())).expectNext(true).verifyComplete();
        StepVerifier.create(alertAdapter.deleteById(ok.getId())).verifyComplete();
    }

    // ── Assignments ───────────────────────────────────────────────────────

    private final AssignmentR2dbcRepository assignments = mock(AssignmentR2dbcRepository.class);
    private final AssignmentPersistenceAdapter assignmentAdapter = new AssignmentPersistenceAdapter(assignments);
    private final LocalDateTime start = LocalDateTime.of(2026, 11, 10, 8, 0);

    private AssignmentEntity assignmentEntity(String status) {
        AssignmentEntity e = new AssignmentEntity();
        e.setId(UUID.randomUUID());
        e.setFleetId(fleet);
        e.setVehicleId(vehicle);
        e.setDriverId(UUID.randomUUID());
        e.setStartDatetime(start);
        e.setEndDatetime(start.plusHours(8));
        e.setStatus(status);
        return e;
    }

    @Test
    void assignment_saveAndStatusMapping() {
        when(assignments.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        Assignment a = new Assignment(null, null, fleet, vehicle, UUID.randomUUID(), start, start.plusHours(8),
                Assignment.Status.IN_PROGRESS, new BigDecimal("12"), "n", null);
        StepVerifier.create(assignmentAdapter.save(a))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals(Assignment.Status.IN_PROGRESS, out.getStatus());
                })
                .verifyComplete();
        UUID id = UUID.randomUUID();
        when(assignments.findById(id)).thenReturn(Mono.just(assignmentEntity(null)));
        StepVerifier.create(assignmentAdapter.findById(id))
                .assertNext(out -> assertEquals(Assignment.Status.PENDING, out.getStatus())).verifyComplete();
    }

    @Test
    void assignment_queriesDelegate() {
        AssignmentEntity e = assignmentEntity("COMPLETED");
        UUID driver = e.getDriverId();
        UUID schedule = UUID.randomUUID();
        UUID exclude = UUID.randomUUID();
        LocalDate day = LocalDate.of(2026, 11, 10);
        when(assignments.findAllByManagerId(manager)).thenReturn(Flux.just(e));
        when(assignments.findByScheduleId(schedule)).thenReturn(Flux.just(e));
        when(assignments.findByVehicleId(vehicle)).thenReturn(Flux.just(e));
        when(assignments.findByDriverId(driver)).thenReturn(Flux.just(e));
        when(assignments.findByDriverIdAndDate(driver, day)).thenReturn(Flux.just(e));
        when(assignments.findByDateRangeAndManagerId(manager, day, day)).thenReturn(Flux.just(e));
        when(assignments.findConflictingByVehicle(vehicle, start, start, exclude)).thenReturn(Flux.just(e));
        when(assignments.findConflictingByDriver(driver, start, start, exclude)).thenReturn(Flux.just(e));
        when(assignments.existsById(e.getId())).thenReturn(Mono.just(false));
        when(assignments.deleteById(e.getId())).thenReturn(Mono.empty());
        for (Flux<Assignment> f : List.of(assignmentAdapter.findAllByManagerId(manager), assignmentAdapter.findAllByScheduleId(schedule),
                assignmentAdapter.findByVehicleId(vehicle), assignmentAdapter.findByDriverId(driver),
                assignmentAdapter.findByDriverIdAndDate(driver, day), assignmentAdapter.findByDateRange(manager, day, day),
                assignmentAdapter.findConflictingByVehicle(vehicle, start, start, exclude),
                assignmentAdapter.findConflictingByDriver(driver, start, start, exclude))) {
            StepVerifier.create(f).assertNext(a -> assertEquals(Assignment.Status.COMPLETED, a.getStatus())).verifyComplete();
        }
        StepVerifier.create(assignmentAdapter.existsById(e.getId())).expectNext(false).verifyComplete();
        StepVerifier.create(assignmentAdapter.deleteById(e.getId())).verifyComplete();
    }
}
