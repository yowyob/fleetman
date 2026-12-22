package com.yowyob.fleet.application.service.integration;

import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.MissionChange;
import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.StopChange;
import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.VehicleChange;
import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.ports.out.IntegrationEventPort;
import com.yowyob.fleet.testsupport.FakeDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.AbstractReactiveTransactionManager;
import org.springframework.transaction.reactive.GenericReactiveTransaction;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Collecte des changements, publication après validation, contexte lu en lot, filtrage du contrat. */
class IntegrationEventRecorderTest {

    private final FakeDb db = new FakeDb();
    private final IntegrationEventPort port = mock(IntegrationEventPort.class);
    private final IntegrationEventRecorder recorder =
            new IntegrationEventRecorder(port, db.client, new MissionReferenceStore(db.client));
    private final TransactionalOperator tx = TransactionalOperator.create(new NoOpTransactionManager());

    private final UUID trip = UUID.randomUUID();
    private final UUID fleet = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();
    private final UUID driver = UUID.randomUUID();
    private final UUID company = UUID.randomUUID();
    private final UUID request = UUID.randomUUID();
    private final UUID stop = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        when(port.missionStatusChanged(any())).thenReturn(Mono.empty());
        when(port.missionStopUpdated(any())).thenReturn(Mono.empty());
        when(port.vehicleStatusChanged(any())).thenReturn(Mono.empty());
        db.on("LEFT JOIN LATERAL", row("id", trip, "trip_code", "TRJ-1", "fleet_id", fleet, "vehicle_id", vehicle,
                "driver_id", driver, "interrupted", true, "company_id", company, "request_id", request,
                "correlation_id", "corr-7"));
        db.on("trip_id = ANY(:trips)", row("trip_id", trip, "system", "app", "ref_type", "order", "ref_id", "CMD-1"));
        db.on("stop_id = ANY(:stops)", row("stop_id", stop, "system", "app", "ref_type", "parcel", "ref_id", "PKG-1"));
        db.on("FROM fleet.vehicles v", row("id", vehicle, "fleet_id", fleet, "license_plate", "LT 1", "company_id", company));
    }

    @Test
    @DisplayName("Only the contract statuses with a real change are kept")
    void relevance() {
        assertTrue(IntegrationEventRecorder.relevant(new MissionChange(trip, "SCHEDULED", "DEPARTED", null, null)));
        assertFalse(IntegrationEventRecorder.relevant(new MissionChange(trip, "DEPARTED", "DEPARTED", null, null)));
        assertTrue(IntegrationEventRecorder.relevant(new MissionChange(trip, "DEPARTED", "DEPARTED", true, "inc")),
                "an interruption keeps the status but is a change");
        assertFalse(IntegrationEventRecorder.relevant(new MissionChange(trip, "RETURNING", "COMPLETED", null, null)));
        assertFalse(IntegrationEventRecorder.relevant(new MissionChange(null, "SCHEDULED", "DEPARTED", null, null)));
        assertTrue(IntegrationEventRecorder.relevant(new StopChange(trip, stop, 1, "SKIPPED", null, null)));
        assertFalse(IntegrationEventRecorder.relevant(new StopChange(trip, stop, 1, "PENDING", null, null)));
        assertTrue(IntegrationEventRecorder.relevant(new VehicleChange(vehicle, "AVAILABLE", "ON_TRIP", null)));
        assertFalse(IntegrationEventRecorder.relevant(new VehicleChange(vehicle, "AVAILABLE", "AVAILABLE", null)));
        assertFalse(IntegrationEventRecorder.relevant(new VehicleChange(vehicle, "AVAILABLE", "OUT_OF_ORDER", null)));
    }

    @Test
    @DisplayName("Without a transaction, events are published at once with their context (tenant, request, references)")
    void noTransaction_publishesWithContext() {
        StepVerifier.create(recorder.record(List.of(
                new MissionChange(trip, "SCHEDULED", "DEPARTED", null, null),
                new StopChange(trip, stop, 2, "COMPLETED", LocalDateTime.of(2026, 11, 24, 11, 0), null),
                new VehicleChange(vehicle, "AVAILABLE", "ON_TRIP", "mission:" + trip)))).verifyComplete();

        ArgumentCaptor<IntegrationEventPort.MissionStatusChanged> mission =
                ArgumentCaptor.forClass(IntegrationEventPort.MissionStatusChanged.class);
        verify(port, timeout(1000)).missionStatusChanged(mission.capture());
        var m = mission.getValue();
        assertEquals("TRJ-1", m.missionCode());
        assertEquals(fleet, m.fleetId());
        assertEquals(vehicle, m.vehicleId());
        assertEquals(driver, m.driverId());
        assertTrue(m.interrupted(), "interruption state read on the trip when the change does not set it");
        assertEquals(request, m.assignmentRequestId());
        assertEquals(company, m.tenantId());
        assertEquals("corr-7", m.correlationId());
        assertEquals(List.of(new ExternalReference("app", "order", "CMD-1")), m.references());

        ArgumentCaptor<IntegrationEventPort.MissionStopUpdated> stopEvent =
                ArgumentCaptor.forClass(IntegrationEventPort.MissionStopUpdated.class);
        verify(port, timeout(1000)).missionStopUpdated(stopEvent.capture());
        assertEquals(Instant.parse("2026-11-24T10:00:00Z"), stopEvent.getValue().at(), "local time of Douala (UTC+1)");
        assertEquals(List.of(new ExternalReference("app", "parcel", "PKG-1")), stopEvent.getValue().references());
        assertEquals("corr-7", stopEvent.getValue().correlationId());

        ArgumentCaptor<IntegrationEventPort.VehicleStatusChanged> vehicleEvent =
                ArgumentCaptor.forClass(IntegrationEventPort.VehicleStatusChanged.class);
        verify(port, timeout(1000)).vehicleStatusChanged(vehicleEvent.capture());
        assertEquals("LT 1", vehicleEvent.getValue().licensePlate());
        assertEquals(company, vehicleEvent.getValue().tenantId());
        assertEquals("mission:" + trip, vehicleEvent.getValue().reason());
        // Une requête par nature de contexte, quel que soit le nombre de changements.
        assertEquals(4, db.executed().size());
    }

    @Test
    @DisplayName("In a transaction, events wait for the commit, keep their order and share one context lookup")
    void transaction_publishesAfterCommitInOrder() {
        Mono<Void> work = recorder.stopUpdated(trip, stop, 1, "ARRIVED", LocalDateTime.now(), null)
                .then(recorder.missionStatusChanged(trip, "DEPARTED", "ARRIVED", null))
                .then(Mono.fromRunnable(() -> verifyNoInteractions(port)));

        StepVerifier.create(tx.transactional(work)).verifyComplete();

        InOrder order = inOrder(port);
        order.verify(port, timeout(1000)).missionStopUpdated(any());
        order.verify(port, timeout(1000)).missionStatusChanged(any());
        assertEquals(1, db.executed().stream().filter(e -> e.sql().contains("LEFT JOIN LATERAL")).count());
    }

    @Test
    @DisplayName("Batches of successive actions are published one after the other, even when Kafka is slow")
    void successiveBatches_keepTheirOrder() {
        List<String> log = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        when(port.missionStatusChanged(any())).thenAnswer(inv -> {
            IntegrationEventPort.MissionStatusChanged e = inv.getArgument(0);
            // Le premier envoi est lent : le second ne doit partir qu'après lui.
            Duration delay = "ARRIVED".equals(e.status()) ? Duration.ofMillis(150) : Duration.ZERO;
            return Mono.delay(delay).doOnSubscribe(x -> log.add("start " + e.status()))
                    .doOnNext(x -> log.add("end " + e.status())).then();
        });

        StepVerifier.create(recorder.missionStatusChanged(trip, "DEPARTED", "ARRIVED", null)).verifyComplete();
        StepVerifier.create(recorder.missionStatusChanged(trip, "ARRIVED", "COMPLETED", null)).verifyComplete();

        verify(port, timeout(2000).times(2)).missionStatusChanged(any());
        for (int i = 0; i < 40 && log.size() < 4; i++) {
            try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        assertEquals(List.of("start ARRIVED", "end ARRIVED", "start COMPLETED", "end COMPLETED"), log);
    }

    @Test
    @DisplayName("Nothing is published when the transaction is rolled back")
    void rollback_publishesNothing() {
        Mono<Void> work = recorder.missionStatusChanged(trip, "DEPARTED", "CANCELLED", "client absent")
                .then(Mono.error(new IllegalStateException("business failure")));

        StepVerifier.create(tx.transactional(work)).expectError(IllegalStateException.class).verify();

        verify(port, after(200).never()).missionStatusChanged(any());
        assertTrue(db.executed().isEmpty());
    }

    @Test
    @DisplayName("A failing event or context lookup never fails the caller, the next events still go out")
    void failuresAreIsolated() {
        when(port.missionStatusChanged(any())).thenReturn(Mono.error(new IllegalStateException("kafka")));
        StepVerifier.create(recorder.record(List.of(new MissionChange(trip, "SCHEDULED", "MISSED", null, "late"),
                new VehicleChange(vehicle, "MAINTENANCE", "AVAILABLE", null)))).verifyComplete();
        verify(port, timeout(1000)).vehicleStatusChanged(any());

        db.onError("FROM fleet.vehicles v", new IllegalStateException("db down"));
        StepVerifier.create(recorder.vehicleStatusChanged(vehicle, "AVAILABLE", "RETIRED", "SOLD")).verifyComplete();
    }

    @Test
    @DisplayName("Irrelevant changes, a deleted mission and the disabled recorder publish nothing")
    void nothingToPublish() {
        StepVerifier.create(recorder.vehicleStatusChanged(vehicle, "ON_TRIP", "ON_TRIP", null)).verifyComplete();
        assertTrue(db.executed().isEmpty());
        StepVerifier.create(IntegrationEventRecorder.disabled().missionStatusChanged(trip, "SCHEDULED", "DEPARTED", null))
                .verifyComplete();
        db.onRows("LEFT JOIN LATERAL", List.of());
        StepVerifier.create(recorder.missionInterrupted(trip, "DEPARTED", UUID.randomUUID())).verifyComplete();
        verify(port, after(200).never()).missionStatusChanged(any());
    }

    @Test
    @DisplayName("Interruption and resumption keep the status and carry the incident id")
    void interruptionAndResumption() {
        UUID incident = UUID.randomUUID();
        StepVerifier.create(recorder.missionResumed(trip, "DEPARTED", incident)).verifyComplete();
        ArgumentCaptor<IntegrationEventPort.MissionStatusChanged> captor =
                ArgumentCaptor.forClass(IntegrationEventPort.MissionStatusChanged.class);
        verify(port, timeout(1000)).missionStatusChanged(captor.capture());
        assertEquals("DEPARTED", captor.getValue().previousStatus());
        assertEquals("DEPARTED", captor.getValue().status());
        assertFalse(captor.getValue().interrupted(), "resumed, whatever the trip row says");
        assertEquals(incident.toString(), captor.getValue().reason());
    }

    /** Gestionnaire de transactions sans base : seulement le cycle begin / commit / rollback et ses synchronisations. */
    static final class NoOpTransactionManager extends AbstractReactiveTransactionManager {
        @Override
        protected Object doGetTransaction(TransactionSynchronizationManager synchronizationManager) {
            return new Object();
        }

        @Override
        protected Mono<Void> doBegin(TransactionSynchronizationManager synchronizationManager, Object transaction,
                                     TransactionDefinition definition) {
            return Mono.empty();
        }

        @Override
        protected Mono<Void> doCommit(TransactionSynchronizationManager synchronizationManager,
                                      GenericReactiveTransaction status) {
            return Mono.empty();
        }

        @Override
        protected Mono<Void> doRollback(TransactionSynchronizationManager synchronizationManager,
                                        GenericReactiveTransaction status) {
            return Mono.empty();
        }
    }
}
