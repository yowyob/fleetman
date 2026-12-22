package com.yowyob.fleet.application.service.integration.assignment;

import com.yowyob.fleet.application.service.AppNotifier;
import com.yowyob.fleet.application.service.TripAvailabilityService;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.AssignmentRequestInput;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.AssignmentRequestView;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.CancelInput;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.Client;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.MissionInput;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.StopInput;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.Trip;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase;
import com.yowyob.fleet.domain.ports.out.IntegrationEventPort;
import com.yowyob.fleet.domain.ports.out.IntegrationEventPort.AssignmentRequestDecided;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Demandes d'affectation côté application cliente : création, lecture, annulation, expiration. */
class AssignmentRequestClientServiceTest {

    static final ZoneId DOUALA = ZoneId.of("Africa/Douala");
    static final LocalDateTime NOW = LocalDateTime.parse("2026-11-24T10:00:00");

    final FakeDb db = new FakeDb();
    final TripAvailabilityService availability = Reactive.mock(TripAvailabilityService.class);
    final ManageTripUseCase trips = Reactive.mock(ManageTripUseCase.class);
    final IntegrationEventPort events = Reactive.mock(IntegrationEventPort.class);
    final AssignmentRequestClientService service =
            new AssignmentRequestClientService(db.client, availability, trips, new AppNotifier(db.client), events);

    final UUID company = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID manager = UUID.randomUUID();
    final UUID vehicle = UUID.randomUUID();
    final UUID driver = UUID.randomUUID();
    final UUID requestId = UUID.randomUUID();
    final UUID tripId = UUID.randomUUID();
    final Client client = new Client(UUID.randomUUID(), "Logistique Akwa", Set.of(company));

    @BeforeEach
    void setUp() {
        service.clock = Clock.fixed(NOW.atZone(DOUALA).toInstant(), DOUALA);
        db.on("FROM fleet.fleets WHERE id = :id AND deleted_at",
                row("id", fleet, "name", "Flotte Douala", "company_id", company, "manager_id", manager));
        db.on("SELECT manager_id FROM fleet.fleets", row("manager_id", manager));
        db.on("FROM fleet.users u WHERE u.id = :user");
    }

    AssignmentRequestInput input(UUID vehicleId, UUID driverId) {
        return new AssignmentRequestInput("ORD-1", fleet, OffsetDateTime.parse("2026-11-25T08:00:00+01:00"),
                OffsetDateTime.parse("2026-11-25T12:00:00+01:00"), vehicleId, driverId,
                new MissionInput("Livraison de 12 colis", "Dépôt de Douala",
                        List.of(new StopInput("DELIVERY", "Client Akwa", null, null, null, null, null, null, null))),
                null, null);
    }

    static Consumer<Throwable> code(String expected) {
        return e -> {
            assertThat(e).isInstanceOf(DomainException.class);
            assertThat(((DomainException) e).getBusinessCode()).isEqualTo(expected);
        };
    }

    void availabilityReturns(List<UUID> vehicles, List<UUID> drivers) {
        when(availability.find(any(), any())).thenReturn(Mono.just(new TripAvailabilityService.Availability(
                vehicles.stream().map(id -> new TripAvailabilityService.VehicleOption(id, "LT-1", null, null, fleet, null,
                        "AVAILABLE", null, null, null)).toList(),
                drivers.stream().map(id -> new TripAvailabilityService.DriverOption(id, "A", "B", null, fleet, null, null)).toList(),
                0, 0)));
    }

    Map<String, Object> request(String status) {
        return row("id", requestId, "client_id", client.id(), "external_ref", "ORD-1", "company_id", company, "fleet_id", fleet,
                "slot_start", LocalDateTime.parse("2026-11-25T08:00:00"), "slot_end", LocalDateTime.parse("2026-11-25T12:00:00"),
                "preferred_vehicle_id", vehicle, "preferred_driver_id", driver, "status", status,
                "vehicle_id", null, "driver_id", null, "trip_id", null, "refusal_code", null, "refusal_reason", null,
                "decided_at", null, "created_at", LocalDateTime.parse("2026-11-24T09:00:00"), "object", "Livraison");
    }

    // ── Création ─────────────────────────────────────────────────────────────

    @Test
    void createStoresPendingRequestInCameroonTimeAndNotifiesTheFleetManager() {
        StepVerifier.create(service.create(client, input(null, null), "corr-42"))
                .assertNext(v -> {
                    assertThat(v.status()).isEqualTo("PENDING");
                    assertThat(v.externalRef()).isEqualTo("ORD-1");
                    assertThat(v.createdAt()).isEqualTo(Instant.parse("2026-11-24T09:00:00Z"));
                    assertThat(v.missionId()).isNull();
                })
                .verifyComplete();

        FakeDb.Executed insert = db.last("INSERT INTO fleet.integration_assignment_requests");
        assertThat(insert.bindings())
                .containsEntry("client", client.id()).containsEntry("company", company).containsEntry("fleet", fleet)
                .containsEntry("start", LocalDateTime.parse("2026-11-25T08:00:00"))
                .containsEntry("expires", LocalDateTime.parse("2026-11-25T06:00:00"))
                .containsEntry("now", NOW);
        assertThat((String) insert.bindings().get("mission")).contains("\"object\":\"Livraison de 12 colis\"")
                .contains("\"stops\":[{\"type\":\"DELIVERY\",\"location\":\"Client Akwa\",\"references\":[]}]");
        assertThat(insert.bindings().get("refs")).isEqualTo("[]");
        assertThat(insert.bindings().get("correlation").toString()).contains("corr-42");

        FakeDb.Executed notif = db.last("INSERT INTO fleet.notifications");
        assertThat(notif.bindings()).containsEntry("user", manager).containsEntry("title", "Nouvelle demande d'affectation");
        assertThat((String) notif.bindings().get("message"))
                .isEqualTo("Logistique Akwa demande une mission le 25/11/2026 de 08:00 à 12:00 (Flotte Douala) : Livraison de 12 colis.");
        assertThat((String) notif.bindings().get("data")).contains("ASSIGNMENT_REQUEST_RECEIVED").contains("assignmentRequestId");
        verify(availability, never()).find(any(), any());
    }

    @Test
    void createRefusesAFleetOutsideTheAuthorisedCompanies() {
        Client other = new Client(client.id(), "X", Set.of(UUID.randomUUID()));
        StepVerifier.create(service.create(other, input(null, null), null)).verifyErrorSatisfies(code("INT_004"));
        assertThat(db.ran("INSERT INTO fleet.integration_assignment_requests")).isFalse();
    }

    @Test
    void createAnswers404ForAnUnknownFleet() {
        db.on("FROM fleet.fleets WHERE id = :id AND deleted_at");
        StepVerifier.create(service.create(client, input(null, null), null)).verifyErrorSatisfies(code("INT_005"));
    }

    @Test
    void duplicateExternalRefGives409WithTheExistingId() {
        UUID existing = UUID.randomUUID();
        db.on("WHERE client_id = :client AND external_ref = :ref", row("id", existing));
        StepVerifier.create(service.create(client, input(null, null), null))
                .verifyErrorSatisfies(e -> {
                    code("INT_101").accept(e);
                    assertThat(e.getMessage()).contains(existing.toString()).contains("ORD-1");
                });
        assertThat(db.ran("INSERT INTO fleet.integration_assignment_requests")).isFalse();
    }

    @Test
    void concurrentDuplicateCaughtByTheUniqueIndexAlsoGives409() {
        UUID existing = UUID.randomUUID();
        String insert = "INSERT INTO fleet.integration_assignment_requests";
        db.onError(insert, new DuplicateKeyException("ux_iar_client_external_ref"));
        // Le contrôle préalable ne voit rien ; la relecture après l'échec de l'insertion trouve la demande concurrente.
        db.onRows("WHERE client_id = :client AND external_ref = :ref", new java.util.AbstractList<Map<String, Object>>() {
            private List<Map<String, Object>> current() {
                return db.ran(insert) ? List.of(row("id", existing)) : List.of();
            }

            @Override
            public Map<String, Object> get(int index) {
                return current().get(index);
            }

            @Override
            public int size() {
                return current().size();
            }
        });
        StepVerifier.create(service.create(client, input(null, null), null))
                .verifyErrorSatisfies(e -> {
                    code("INT_101").accept(e);
                    assertThat(e.getMessage()).contains(existing.toString());
                });
        assertThat(db.count("WHERE client_id = :client AND external_ref = :ref")).isEqualTo(2);
    }

    @Test
    void preferredResourcesMustBelongToTheFleet() {
        db.on("FROM fleet.vehicles WHERE id = :id", row("fleet_id", UUID.randomUUID()));
        StepVerifier.create(service.create(client, input(vehicle, null), null)).verifyErrorSatisfies(code("INT_105"));
        db.on("FROM fleet.vehicles WHERE id = :id");
        StepVerifier.create(service.create(client, input(vehicle, null), null)).verifyErrorSatisfies(code("INT_105"));
        db.on("FROM fleet.drivers WHERE user_id = :id", row("fleet_id", UUID.randomUUID()));
        StepVerifier.create(service.create(client, input(null, driver), null)).verifyErrorSatisfies(code("INT_106"));
    }

    @Test
    void preferredResourcesMustBeFreeOnTheSlotForTheFleetManager() {
        db.on("FROM fleet.vehicles WHERE id = :id", row("fleet_id", fleet));
        db.on("FROM fleet.drivers WHERE user_id = :id", row("fleet_id", fleet));
        availabilityReturns(List.of(), List.of(driver));
        StepVerifier.create(service.create(client, input(vehicle, driver), null)).verifyErrorSatisfies(code("TRP_013"));

        availabilityReturns(List.of(vehicle), List.of());
        StepVerifier.create(service.create(client, input(vehicle, driver), null)).verifyErrorSatisfies(code("TRP_014"));

        availabilityReturns(List.of(vehicle), List.of(driver));
        StepVerifier.create(service.create(client, input(vehicle, driver), null))
                .assertNext(v -> {
                    assertThat(v.vehicleId()).isEqualTo(vehicle);
                    assertThat(v.driverId()).isEqualTo(driver);
                })
                .verifyComplete();
        ArgumentCaptor<TripAvailabilityService.Query> query = ArgumentCaptor.forClass(TripAvailabilityService.Query.class);
        verify(availability, org.mockito.Mockito.atLeastOnce()).find(eq(manager), query.capture());
        assertThat(query.getValue().start()).isEqualTo(LocalDateTime.parse("2026-11-25T08:00:00"));
        assertThat(query.getValue().fleetId()).isEqualTo(fleet);
        assertThat(query.getValue().vehicleId()).isEqualTo(vehicle);
    }

    // ── Lecture ──────────────────────────────────────────────────────────────

    @Test
    void getIsLimitedToTheCreatingApplication() {
        StepVerifier.create(service.get(client, requestId)).verifyErrorSatisfies(code("INT_005"));
        assertThat(db.last("FROM fleet.integration_assignment_requests WHERE id = :id AND client_id = :client").bindings())
                .containsEntry("client", client.id());
    }

    @Test
    void getAnswers403OnceTheCompanyWithdrewTheApplication() {
        db.on("WHERE id = :id AND client_id = :client", request("PENDING"));
        Client withdrawn = new Client(client.id(), client.name(), Set.of());
        StepVerifier.create(service.get(withdrawn, requestId)).verifyErrorSatisfies(code("INT_004"));
    }

    @Test
    void viewShowsPreferredResourcesWhilePendingThenRetainedOnesAndRefusal() {
        db.on("WHERE id = :id AND client_id = :client", request("PENDING"));
        StepVerifier.create(service.get(client, requestId))
                .assertNext(v -> {
                    assertThat(v.vehicleId()).isEqualTo(vehicle);
                    assertThat(v.driverId()).isEqualTo(driver);
                    assertThat(v.refusal()).isNull();
                    assertThat(v.createdAt()).isEqualTo(Instant.parse("2026-11-24T08:00:00Z"));
                })
                .verifyComplete();

        UUID retained = UUID.randomUUID();
        Map<String, Object> accepted = request("ACCEPTED");
        accepted.put("vehicle_id", retained);
        accepted.put("trip_id", tripId);
        accepted.put("decided_at", LocalDateTime.parse("2026-11-24T09:30:00"));
        AssignmentRequestView a = AssignmentRequestClientService.view(rowOf(accepted));
        assertThat(a.vehicleId()).isEqualTo(retained);
        assertThat(a.driverId()).isNull();
        assertThat(a.missionId()).isEqualTo(tripId);
        assertThat(a.decidedAt()).isEqualTo(Instant.parse("2026-11-24T08:30:00Z"));

        Map<String, Object> refused = request("REFUSED");
        refused.put("refusal_code", "TRP_013");
        refused.put("refusal_reason", "Plus de camion libre");
        AssignmentRequestView r = AssignmentRequestClientService.view(rowOf(refused));
        assertThat(r.refusal()).isEqualTo(new AssignmentRequestClientService.Refusal("TRP_013", "Plus de camion libre"));
        assertThat(r.vehicleId()).isNull();
    }

    AssignmentRequestClientService.Row rowOf(Map<String, Object> m) {
        return new AssignmentRequestClientService.Row((UUID) m.get("id"), (UUID) m.get("client_id"), (String) m.get("external_ref"),
                (UUID) m.get("company_id"), (UUID) m.get("fleet_id"), (LocalDateTime) m.get("slot_start"),
                (LocalDateTime) m.get("slot_end"), (UUID) m.get("preferred_vehicle_id"), (UUID) m.get("preferred_driver_id"),
                (String) m.get("status"), (UUID) m.get("vehicle_id"), (UUID) m.get("driver_id"), (UUID) m.get("trip_id"),
                (String) m.get("refusal_code"), (String) m.get("refusal_reason"), (LocalDateTime) m.get("decided_at"),
                (LocalDateTime) m.get("created_at"), (String) m.get("object"));
    }

    // ── Annulation ───────────────────────────────────────────────────────────

    @Test
    void cancelNeedsAReasonOfAtMost500Characters() {
        StepVerifier.create(service.cancel(client, requestId, new CancelInput(" "))).verifyErrorSatisfies(code("INT_102"));
        StepVerifier.create(service.cancel(client, requestId, null)).verifyErrorSatisfies(code("INT_102"));
        StepVerifier.create(service.cancel(client, requestId, new CancelInput("x".repeat(501)))).verifyErrorSatisfies(code("INT_102"));
    }

    @Test
    void cancelPendingRequestOnlyIfStillPendingAndNotifiesTheManager() {
        db.on("WHERE id = :id AND client_id = :client", request("PENDING"));
        StepVerifier.create(service.cancel(client, requestId, new CancelInput("Commande annulée par le client")))
                .assertNext(v -> assertThat(v.id()).isEqualTo(requestId))
                .verifyComplete();
        FakeDb.Executed update = db.last("SET status = 'CANCELLED'");
        assertThat(update.sql()).contains("WHERE id = :id AND status = :expected");
        assertThat(update.bindings()).containsEntry("expected", "PENDING").containsEntry("reason", "Commande annulée par le client");
        assertThat((String) db.last("INSERT INTO fleet.notifications").bindings().get("message"))
                .startsWith("Logistique Akwa a annulé sa demande ORD-1 le 25/11/2026 de 08:00 à 12:00 (Livraison).")
                .endsWith("Motif : Commande annulée par le client");
        verify(trips, never()).cancelTrip(any(), any(), any());
    }

    @Test
    void cancelAcceptedRequestCancelsTheScheduledMissionAsTheFleetManager() {
        Map<String, Object> accepted = request("ACCEPTED");
        accepted.put("trip_id", tripId);
        db.on("WHERE id = :id AND client_id = :client", accepted);
        db.on("SELECT status FROM fleet.trips", row("status", "SCHEDULED"));
        when(trips.cancelTrip(any(), any(), any())).thenReturn(Mono.just(mock(Trip.class)));

        StepVerifier.create(service.cancel(client, requestId, new CancelInput("Plus besoin"))).expectNextCount(1).verifyComplete();

        verify(trips).cancelTrip(tripId, "Annulé par Logistique Akwa : Plus besoin", manager);
        assertThat(db.last("SET status = 'CANCELLED'").bindings()).containsEntry("expected", "ACCEPTED");
        assertThat((String) db.last("INSERT INTO fleet.notifications").bindings().get("message"))
                .contains("la mission prévue est annulée");
    }

    @Test
    void cancelAcceptedRequestWhoseMissionDepartedIsRefused() {
        Map<String, Object> accepted = request("ACCEPTED");
        accepted.put("trip_id", tripId);
        db.on("WHERE id = :id AND client_id = :client", accepted);
        db.on("SELECT status FROM fleet.trips", row("status", "DEPARTED"));
        StepVerifier.create(service.cancel(client, requestId, new CancelInput("Trop tard"))).verifyErrorSatisfies(code("INT_108"));
        verify(trips, never()).cancelTrip(any(), any(), any());
        assertThat(db.ran("SET status = 'CANCELLED'")).isFalse();
    }

    @Test
    void cancelAcceptedRequestWhoseMissionIsGoneOnlyClosesTheRequest() {
        Map<String, Object> accepted = request("ACCEPTED");
        accepted.put("trip_id", tripId);
        db.on("WHERE id = :id AND client_id = :client", accepted);
        db.on("SELECT status FROM fleet.trips", row("status", "CANCELLED"));
        StepVerifier.create(service.cancel(client, requestId, new CancelInput("x"))).expectNextCount(1).verifyComplete();
        verify(trips, never()).cancelTrip(any(), any(), any());
        assertThat(db.ran("SET status = 'CANCELLED'")).isTrue();
    }

    @Test
    void closedRequestsCannotBeCancelled() {
        for (String status : List.of("REFUSED", "EXPIRED", "CANCELLED")) {
            db.on("WHERE id = :id AND client_id = :client", request(status));
            StepVerifier.create(service.cancel(client, requestId, new CancelInput("x"))).verifyErrorSatisfies(code("INT_107"));
        }
        assertThat(db.ran("SET status = 'CANCELLED'")).isFalse();
    }

    @Test
    void cancelRacingWithADecisionIsRefused() {
        db.on("WHERE id = :id AND client_id = :client", request("PENDING"));
        db.onUpdate("SET status = 'CANCELLED'", 0);
        StepVerifier.create(service.cancel(client, requestId, new CancelInput("x"))).verifyErrorSatisfies(code("INT_107"));
        assertThat(db.count("SET status = 'CANCELLED'")).isEqualTo(2);
    }

    @Test
    void tripReasonIsPrefixedAndBounded() {
        assertThat(AssignmentRequestClientService.tripReason("App", "Motif")).isEqualTo("Annulé par App : Motif");
        assertThat(AssignmentRequestClientService.tripReason("App", "m".repeat(500))).hasSize(500);
    }

    // ── Expiration ───────────────────────────────────────────────────────────

    @Test
    void expireDueMovesPendingToExpiredAtomicallyAndPublishesTheDecision() {
        db.on("SET status = 'EXPIRED'", row("id", requestId, "external_ref", "ORD-1", "company_id", company,
                "correlation_id", "corr-1"));
        when(events.assignmentRequestDecided(any())).thenReturn(Mono.empty());

        StepVerifier.create(service.expireDue()).expectNext(1L).verifyComplete();

        FakeDb.Executed update = db.last("SET status = 'EXPIRED'");
        assertThat(update.sql()).contains("WHERE status = 'PENDING' AND expires_at <= :now").contains("RETURNING");
        assertThat(update.bindings()).containsEntry("now", NOW);
        ArgumentCaptor<AssignmentRequestDecided> event = ArgumentCaptor.forClass(AssignmentRequestDecided.class);
        verify(events).assignmentRequestDecided(event.capture());
        assertThat(event.getValue()).isEqualTo(new AssignmentRequestDecided(requestId, "ORD-1", "EXPIRED", null, null, null,
                null, null, company, "corr-1"));
    }

    @Test
    void expireDueSurvivesAPublicationFailure() {
        db.on("SET status = 'EXPIRED'", row("id", requestId, "external_ref", "A", "company_id", company, "correlation_id", null),
                row("id", UUID.randomUUID(), "external_ref", "B", "company_id", company, "correlation_id", null));
        when(events.assignmentRequestDecided(any())).thenReturn(Mono.error(new IllegalStateException("kafka")));
        StepVerifier.create(service.expireDue()).expectNext(2L).verifyComplete();
    }

    @Test
    void slotLabelCoversOneOrTwoDays() {
        assertThat(AssignmentRequestClientService.slot(LocalDateTime.parse("2026-11-25T22:00"), LocalDateTime.parse("2026-11-26T06:00")))
                .isEqualTo("du 25/11/2026 22:00 au 26/11/2026 06:00");
    }
}
