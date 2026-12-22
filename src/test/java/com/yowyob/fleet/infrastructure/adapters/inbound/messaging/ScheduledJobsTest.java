package com.yowyob.fleet.infrastructure.adapters.inbound.messaging;

import com.yowyob.fleet.domain.model.Budget;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.DriverScore;
import com.yowyob.fleet.domain.model.Fleet;
import com.yowyob.fleet.domain.model.KpiSnapshot;
import com.yowyob.fleet.domain.model.MaintenanceAlert;
import com.yowyob.fleet.domain.ports.in.ComputeDriverScoreUseCase;
import com.yowyob.fleet.domain.ports.in.KpiUseCase;
import com.yowyob.fleet.domain.ports.in.ManageMaintenancePlanUseCase;
import com.yowyob.fleet.domain.ports.out.BudgetPersistencePort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.FleetRepositoryPort;
import com.yowyob.fleet.domain.ports.out.NotificationHistoryRepositoryPort;
import com.yowyob.fleet.domain.ports.out.OperationEventPort;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.SendNotificationRequest;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.NotificationApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.support.FakeDatabaseClient;
import com.yowyob.fleet.infrastructure.messaging.EventCodec;
import com.yowyob.fleet.infrastructure.messaging.EventEnvelope;
import com.yowyob.fleet.infrastructure.messaging.EventTypes;
import com.yowyob.fleet.infrastructure.messaging.VersionedEventPublisher;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Scheduled jobs and the Kafka operation consumer, run synchronously against mocked ports. */
class ScheduledJobsTest {

    private final FleetRepositoryPort fleets = mock(FleetRepositoryPort.class);
    private final UUID fleetId = UUID.randomUUID();
    private final UUID managerId = UUID.randomUUID();

    private Fleet fleet() {
        return new Fleet(fleetId, managerId, "North", null, BigDecimal.TEN, null, 1, null);
    }

    private Budget budget(Budget.AlertLevel level, boolean sent80, boolean sent100) {
        return new Budget(UUID.randomUUID(), Budget.BudgetScope.FLEET, fleetId, managerId, LocalDate.now(),
                new BigDecimal("1000"), new BigDecimal("900"), level, sent80, sent100, null, null, null);
    }

    @Test
    void budgetAlertJob_marksAlertsOnceAndSavesOnlyWhenChanged() {
        BudgetPersistencePort budgets = mock(BudgetPersistencePort.class);
        Budget warning = budget(Budget.AlertLevel.WARNING, false, false);
        Budget exceeded = budget(Budget.AlertLevel.EXCEEDED, true, false);
        Budget alreadySent = budget(Budget.AlertLevel.WARNING, true, false);
        when(fleets.findAll()).thenReturn(Flux.just(fleet()));
        when(budgets.findActiveByManagerId(eq(managerId), any())).thenReturn(Flux.just(warning, exceeded, alreadySent));
        when(budgets.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));

        new BudgetAlertJob(budgets, fleets).checkBudgetAlerts();

        assertTrue(warning.isAlert80Sent());
        assertTrue(exceeded.isAlert100Sent());
        verify(budgets, times(2)).save(any());
        verify(budgets, never()).save(alreadySent);
    }

    @Test
    void budgetAlertJob_survivesPersistenceErrors() {
        BudgetPersistencePort budgets = mock(BudgetPersistencePort.class);
        when(fleets.findAll()).thenReturn(Flux.just(fleet()));
        when(budgets.findActiveByManagerId(any(), any())).thenReturn(Flux.error(new IllegalStateException("db")));
        new BudgetAlertJob(budgets, fleets).checkBudgetAlerts();
    }

    @Test
    void kpiJob_recalculatesFleetVehiclesAndDriversForEachPeriod() {
        KpiUseCase kpis = mock(KpiUseCase.class);
        VehicleLocalR2dbcRepository vehicles = mock(VehicleLocalR2dbcRepository.class);
        DriverPersistencePort drivers = mock(DriverPersistencePort.class);
        VehicleLocalEntity v = new VehicleLocalEntity();
        v.setId(UUID.randomUUID());
        UUID driverId = UUID.randomUUID();
        when(fleets.findAll()).thenReturn(Flux.just(fleet()));
        when(kpis.recalculateFleetKpi(eq(fleetId), any(), any())).thenReturn(Mono.empty());
        when(vehicles.findByFleetId(fleetId)).thenReturn(Flux.just(v));
        when(kpis.recalculateVehicleKpi(eq(v.getId()), any(), any())).thenReturn(Mono.error(new IllegalStateException("bad data")));
        when(drivers.findAllByFleetId(fleetId)).thenReturn(Flux.just(new Driver(driverId, fleetId, "L", "ACTIVE", null, null, null)));
        when(kpis.recalculateDriverKpi(eq(driverId), any(), any())).thenReturn(Mono.empty());

        KpiCalculationJob job = new KpiCalculationJob(kpis, fleets, vehicles, drivers);
        job.calculateDailyKpis();
        job.calculateWeeklyKpis();
        job.calculateMonthlyKpis();
        job.calculateYearlyKpis();

        for (KpiSnapshot.PeriodType p : KpiSnapshot.PeriodType.values()) {
            verify(kpis).recalculateFleetKpi(eq(fleetId), eq(p), any());
            // A failing vehicle does not stop the drivers from being processed.
            verify(kpis).recalculateDriverKpi(eq(driverId), eq(p), any());
        }
        verify(kpis).recalculateFleetKpi(fleetId, KpiSnapshot.PeriodType.MONTHLY, LocalDate.now().withDayOfMonth(1));
    }

    @Test
    void scoringJob_computesWeeklyAndMonthlyScoresForPreviousPeriod() {
        ComputeDriverScoreUseCase scoring = mock(ComputeDriverScoreUseCase.class);
        when(fleets.findAll()).thenReturn(Flux.just(fleet()));
        when(scoring.calculateFleetScores(eq(fleetId), any(), any())).thenReturn(Flux.empty());
        ScoringCalculationJob job = new ScoringCalculationJob(scoring, fleets);
        job.calculateWeeklyScores();
        job.calculateMonthlyScores();
        verify(scoring).calculateFleetScores(fleetId, DriverScore.PeriodType.MONTHLY, LocalDate.now().minusMonths(1).withDayOfMonth(1));
        verify(scoring).calculateFleetScores(eq(fleetId), eq(DriverScore.PeriodType.WEEKLY), any());
    }

    @Test
    void preventiveMaintenanceJob_evaluatesEachManagerOnce() {
        ManageMaintenancePlanUseCase plans = mock(ManageMaintenancePlanUseCase.class);
        Fleet second = new Fleet(UUID.randomUUID(), managerId, "South", null, BigDecimal.ONE, null, 0, null);
        when(fleets.findAll()).thenReturn(Flux.just(fleet(), second));
        MaintenanceAlert overdue = mock(MaintenanceAlert.class);
        when(overdue.getStatus()).thenReturn(MaintenanceAlert.AlertStatus.OVERDUE);
        when(overdue.getKmRemaining()).thenReturn(-120f);
        MaintenanceAlert due = mock(MaintenanceAlert.class);
        when(due.getStatus()).thenReturn(MaintenanceAlert.AlertStatus.DUE);
        MaintenanceAlert upcoming = mock(MaintenanceAlert.class);
        when(upcoming.getStatus()).thenReturn(MaintenanceAlert.AlertStatus.UPCOMING);
        when(upcoming.getDaysRemaining()).thenReturn(5);
        MaintenanceAlert resolved = mock(MaintenanceAlert.class);
        when(resolved.getStatus()).thenReturn(MaintenanceAlert.AlertStatus.RESOLVED);
        when(plans.evaluateAllPlans(managerId)).thenReturn(Flux.just(overdue, due, upcoming, resolved, mock(MaintenanceAlert.class)));

        new PreventiveMaintenanceCheckJob(plans, fleets).checkPreventiveMaintenance();
        verify(plans, times(1)).evaluateAllPlans(managerId);
    }

    @Test
    void monthlyEnvelopeJob_insertsMissingEnvelopesAndIgnoresErrors() {
        FakeDatabaseClient db = new FakeDatabaseClient().updated("fleet.budgets", 2);
        MonthlyFleetEnvelopeJob job = new MonthlyFleetEnvelopeJob(db.client());
        job.onStartup();
        job.createMissingEnvelopes();
        assertEquals(2, db.executed.size());
        assertTrue(db.last().sql().contains("INSERT INTO fleet.budget_events"));

        FakeDatabaseClient failing = new FakeDatabaseClient().error("fleet.budgets", new IllegalStateException("db down"));
        new MonthlyFleetEnvelopeJob(failing.client()).createMissingEnvelopes();
    }

    @Test
    void operationEventConsumer_pushesNotificationsToTheFleetManager() {
        NotificationHistoryRepositoryPort history = mock(NotificationHistoryRepositoryPort.class);
        NotificationApiClient push = mock(NotificationApiClient.class);
        when(push.sendNotification(any())).thenReturn(Mono.empty());
        OperationEventConsumer consumer = new OperationEventConsumer(history, push);

        consumer.handleOperationEvent(wire(EventTypes.MAINTENANCE_CREATED, new OperationEventPort.MaintenanceCreatedEvent(UUID.randomUUID(), "Brakes",
                UUID.randomUUID(), null, null, managerId)));
        consumer.handleOperationEvent(wire(EventTypes.INCIDENT_REPORTED, new OperationEventPort.IncidentReportedEvent(UUID.randomUUID(), "ACCIDENT", "HIGH",
                UUID.randomUUID(), "LT-1", null, managerId, true)));
        consumer.handleOperationEvent(wire(EventTypes.INCIDENT_REPORTED, new OperationEventPort.IncidentReportedEvent(UUID.randomUUID(), "BREAKDOWN", "LOW",
                UUID.randomUUID(), null, null, managerId, false)));
        // Without a manager or with an unknown payload nothing is sent.
        consumer.handleOperationEvent(wire(EventTypes.MAINTENANCE_CREATED, new OperationEventPort.MaintenanceCreatedEvent(UUID.randomUUID(), "X", null, null, null, null)));
        consumer.handleOperationEvent(wire(EventTypes.INCIDENT_REPORTED, new OperationEventPort.IncidentReportedEvent(UUID.randomUUID(), "X", "LOW", null, null, null, null, false)));
        consumer.handleOperationEvent(new ConsumerRecord<>("operation-events-topic", 0, 1L, "k", "\"unknown\""));

        ArgumentCaptor<SendNotificationRequest> c = ArgumentCaptor.forClass(SendNotificationRequest.class);
        verify(push, times(3)).sendNotification(c.capture());
        assertEquals(List.of(8, 10, 9), c.getAllValues().stream().map(SendNotificationRequest::templateId).toList());
        assertEquals(List.of(managerId.toString()), c.getAllValues().get(0).to());
    }

    /** Builds the record as the versioned producer puts it on the wire. */
    private static ConsumerRecord<String, String> wire(String type, Object event) {
        ProducerRecord<String, Object> produced = VersionedEventPublisher.toRecord("operation-events-topic", "k",
                EventEnvelope.of(type, 1, null, null, event));
        return new ConsumerRecord<>(produced.topic(), 0, 7L, -1L, TimestampType.CREATE_TIME, -1, -1,
                produced.key(), EventCodec.toJson(produced.value()), produced.headers(), Optional.empty());
    }
}
