package com.yowyob.fleet.infrastructure.adapters.inbound.messaging;

import com.yowyob.fleet.application.service.AppNotifier;
import com.yowyob.fleet.application.service.SubscriptionAdminService;
import com.yowyob.fleet.application.service.SubscriptionJournal;
import com.yowyob.fleet.application.service.TripNotifier;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DriverEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.FleetEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FleetR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.support.FakeDatabaseClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.infrastructure.support.FakeDatabaseClient.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Scheduled jobs that work through SQL (DatabaseClient) and the Kernel business event consumer. */
class DatabaseJobsAndKernelEventsTest {

    /** Événements des applications clientes : simulés (réponse vide), vérifiés par les tests dédiés. */
    private final com.yowyob.fleet.application.service.integration.IntegrationEventRecorder events = org.mockito.Mockito.mock(com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.class, inv -> reactor.core.publisher.Mono.empty());


    private final UUID fleet = UUID.randomUUID();
    private final UUID driver = UUID.randomUUID();
    private final LocalDateTime start = LocalDateTime.of(2026, 11, 10, 8, 0);

    @Test
    void planningAutomation_marksMissedTripsClosesShiftsAndArchivesSchedules() {
        TripNotifier notifier = mock(TripNotifier.class);
        when(notifier.missed(any(), any(), any(), any(), eq(2))).thenReturn(Mono.empty());
        UUID trip = UUID.randomUUID();
        FakeDatabaseClient db = new FakeDatabaseClient()
                .rows("SET status = 'MISSED'", List.of(row("id", trip, "trip_code", "TRJ-1", "fleet_id", fleet, "driver_id", driver)));
        PlanningAutomationJob job = new PlanningAutomationJob(db.client(), notifier, events);
        job.onStartup();

        verify(notifier).missed(trip, "TRJ-1", fleet, driver, 2);
        // Les missions manquées partent en un lot d'événements (motif = cancel_reason renvoyé par l'UPDATE).
        verify(events).record(List.of(new com.yowyob.fleet.application.service.integration.IntegrationEventRecorder
                .MissionChange(trip, "SCHEDULED", "MISSED", null, null)));
        assertTrue(db.find("'NO_SHOW'").sql().contains("fleet.assignments"));
        assertTrue(db.find("'COMPLETED', updated_at").sql().contains("actual_km"));
        var archive = db.find("fleet.schedules");
        assertEquals(LocalDate.now().minusDays(3), archive.binds().get("limit"));
    }

    @Test
    void planningAutomation_errorsDoNotEscape() {
        FakeDatabaseClient db = new FakeDatabaseClient().error("SET status = 'MISSED'", new IllegalStateException("db down"));
        new PlanningAutomationJob(db.client(), mock(TripNotifier.class), com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.disabled()).run();
        assertTrue(db.find("MISSED").sql().contains("fleet.trips")); // later statements are built eagerly but never run
    }

    @Test
    void workforceAlerts_notifyManagerForUnacknowledgedAndDriverForNoShow() {
        AppNotifier notifier = mock(AppNotifier.class);
        when(notifier.toFleetManager(any(), any(), anyString(), anyString(), any(), anyString(), any())).thenReturn(Mono.empty());
        when(notifier.toUser(any(), any(), anyString(), anyString(), any(), anyString(), any())).thenReturn(Mono.empty());
        UUID shift = UUID.randomUUID();
        FakeDatabaseClient db = new FakeDatabaseClient()
                .rows("unack_alerted_at = :now", List.of(
                        row("id", shift, "fleet_id", fleet, "driver_id", driver, "start_datetime", start,
                                "end_datetime", start.plusHours(8), "driver_name", "Ann Doe", "license_plate", "LT-1"),
                        row("id", UUID.randomUUID(), "fleet_id", fleet, "driver_id", driver, "start_datetime", start,
                                "end_datetime", start.plusHours(8), "driver_name", null)))
                .rows("no_show_notified_at = :now", List.of(
                        row("id", shift, "fleet_id", fleet, "driver_id", driver, "start_datetime", start,
                                "end_datetime", start.plusHours(8), "driver_name", "")));
        new WorkforceAlertJob(db.client(), notifier).onStartup();

        ArgumentCaptor<String> messages = ArgumentCaptor.forClass(String.class);
        verify(notifier, org.mockito.Mockito.times(2)).toFleetManager(eq(fleet), isNull(), eq("Poste non confirmé"),
                messages.capture(), eq(AppNotifier.Level.WARNING), eq("SHIFT_UNACKNOWLEDGED"), any());
        assertTrue(messages.getAllValues().get(0).startsWith("Ann Doe"));
        assertTrue(messages.getAllValues().get(0).contains("(LT-1)"));
        assertTrue(messages.getAllValues().get(1).startsWith("Le chauffeur"));
        verify(notifier).toUser(eq(driver), isNull(), eq("Absence au poste"), anyString(), any(), eq("SHIFT_NO_SHOW"), any());
    }

    @Test
    void documentExpiry_notifiesRecipientsWithLevelByUrgency() {
        AppNotifier notifier = mock(AppNotifier.class);
        when(notifier.toUser(any(), any(), anyString(), anyString(), any(), anyString(), any())).thenReturn(Mono.empty());
        UUID vehicle = UUID.randomUUID();
        UUID manager = UUID.randomUUID();
        FakeDatabaseClient db = new FakeDatabaseClient().rows("fleet.document_alerts", List.of(
                row("id", UUID.randomUUID(), "user_id", driver, "alert_type", "EXPIRED", "target_type", "DRIVER",
                        "target_id", driver, "message", "Ann : Permis a expiré le 01/11/2026."),
                row("id", UUID.randomUUID(), "user_id", manager, "alert_type", "J7", "target_type", "VEHICLE",
                        "target_id", vehicle, "message", "LT-1 : Assurance expire le 15/11/2026."),
                row("id", UUID.randomUUID(), "user_id", manager, "alert_type", "J30", "target_type", "MANAGER",
                        "target_id", manager, "message", "Bob : CNI expire le 05/12/2026.")));
        new DocumentExpiryCheckJob(db.client(), notifier).onStartup();

        assertFalse(db.last().sql().contains("LABELS"));
        verify(notifier).toUser(eq(driver), isNull(), eq("Document expiré"),
                org.mockito.ArgumentMatchers.contains("Déposez la nouvelle pièce"), eq(AppNotifier.Level.WARNING), eq("DOCUMENT_EXPIRED"), any());
        verify(notifier).toUser(eq(manager), isNull(), eq("Document bientôt expiré"),
                eq("LT-1 : Assurance expire le 15/11/2026."), eq(AppNotifier.Level.WARNING), eq("DOCUMENT_EXPIRING"), any());
        verify(notifier).toUser(eq(manager), isNull(), eq("Document bientôt expiré"),
                org.mockito.ArgumentMatchers.contains("renouvellement"), eq(AppNotifier.Level.INFO), eq("DOCUMENT_EXPIRING"), any());
    }

    @Test
    void subscriptionExpiry_expiresOverdueCompaniesAndSendsReminders() {
        SubscriptionJournal journal = mock(SubscriptionJournal.class);
        SubscriptionAdminService admin = mock(SubscriptionAdminService.class);
        when(journal.log(any())).thenReturn(Mono.empty());
        when(journal.notifyAdmin(any(), anyString())).thenReturn(Mono.empty());
        when(admin.sendDueReminders()).thenReturn(Mono.error(new IllegalStateException("smtp down")));
        UUID company = UUID.randomUUID();
        FakeDatabaseClient db = new FakeDatabaseClient()
                .rows("FROM fleet.companies c", List.of(row("user_id", company, "grace_days", 7)));
        SubscriptionExpiryJob job = new SubscriptionExpiryJob(db.client(), journal, admin);
        job.expireSubscriptions();
        job.remindExpiringSubscriptions();

        assertEquals(company, db.find("SET subscription_status = 'EXPIRED'").binds().get("id"));
        ArgumentCaptor<SubscriptionJournal.Entry> entry = ArgumentCaptor.forClass(SubscriptionJournal.Entry.class);
        verify(journal).log(entry.capture());
        assertEquals("EXPIRED", entry.getValue().type());
        verify(journal).notifyAdmin(eq(company), anyString());
    }

    // ── Kernel business events ────────────────────────────────────────────

    private final FleetR2dbcRepository fleets = mock(FleetR2dbcRepository.class);
    private final VehicleLocalR2dbcRepository vehicles = mock(VehicleLocalR2dbcRepository.class);
    private final DriverR2dbcRepository drivers = mock(DriverR2dbcRepository.class);
    private final UserLocalR2dbcRepository users = mock(UserLocalR2dbcRepository.class);
    private final KernelEventConsumer consumer = new KernelEventConsumer(fleets, vehicles, drivers, users, events);

    @Test
    void organizationSuspended_deactivatesTheFleetManager() {
        UUID org = UUID.randomUUID();
        UUID manager = UUID.randomUUID();
        FleetEntity f = new FleetEntity();
        f.setManagerId(manager);
        UserLocalEntity u = UserLocalEntity.builder().id(manager).isActive(true).build();
        when(fleets.findAllByKernelOrganizationId(org)).thenReturn(reactor.core.publisher.Flux.just(f));
        when(users.findById(manager)).thenReturn(Mono.just(u));
        when(users.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        consumer.onKernelEvent(new KernelEventConsumer.KernelBusinessEvent("ORGANIZATION_SUSPENDED", org.toString(), Map.of()));
        assertFalse(u.isActive());
    }

    @Test
    void resourceStatusChanged_updatesVehicleStatus() {
        UUID resource = UUID.randomUUID();
        VehicleLocalEntity v = new VehicleLocalEntity();
        v.setId(UUID.randomUUID());
        v.setStatus("AVAILABLE");
        when(vehicles.findByKernelResourceId(resource)).thenReturn(Mono.just(v));
        when(vehicles.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        consumer.onKernelEvent(new KernelEventConsumer.KernelBusinessEvent("RESOURCE_STATUS_CHANGED", resource.toString(),
                Map.of("status", "MAINTENANCE")));
        assertEquals("MAINTENANCE", v.getStatus());
        verify(events).vehicleStatusChanged(v.getId(), "AVAILABLE", "MAINTENANCE", "kernel");
    }

    @Test
    void actorDeactivated_deactivatesTheDriverAccount() {
        UUID actor = UUID.randomUUID();
        DriverEntity d = new DriverEntity();
        d.setUserId(driver);
        UserLocalEntity u = UserLocalEntity.builder().id(driver).isActive(true).build();
        when(drivers.findByKernelActorId(actor)).thenReturn(Mono.just(d));
        when(users.findById(driver)).thenReturn(Mono.just(u));
        when(users.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        consumer.onKernelEvent(new KernelEventConsumer.KernelBusinessEvent("ACTOR_DEACTIVATED", actor.toString(), null));
        assertFalse(u.isActive());
    }

    @Test
    void malformedOrUnknownEvents_areIgnored() {
        consumer.onKernelEvent(null);
        consumer.onKernelEvent(new KernelEventConsumer.KernelBusinessEvent(null, "x", null));
        consumer.onKernelEvent(new KernelEventConsumer.KernelBusinessEvent("UNKNOWN", "x", null));
        consumer.onKernelEvent(new KernelEventConsumer.KernelBusinessEvent("ORGANIZATION_SUSPENDED", "not-a-uuid", null));
        consumer.onKernelEvent(new KernelEventConsumer.KernelBusinessEvent("ACTOR_DEACTIVATED", "not-a-uuid", null));
        consumer.onKernelEvent(new KernelEventConsumer.KernelBusinessEvent("RESOURCE_STATUS_CHANGED", "x", null));
        consumer.onKernelEvent(new KernelEventConsumer.KernelBusinessEvent("RESOURCE_STATUS_CHANGED", "x", Map.of()));
        consumer.onKernelEvent(new KernelEventConsumer.KernelBusinessEvent("RESOURCE_STATUS_CHANGED", "not-a-uuid", Map.of("status", "X")));
        verify(users, never()).save(any());
        verify(vehicles, never()).save(any());
    }
}
