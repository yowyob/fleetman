package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder;

import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.TripStopRules.StopInput;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase.TripDetailInput;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripDetailEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripStopEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripDetailR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripStopR2dbcRepository;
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
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Multi-stop tours: plan editing before departure and stop execution on the road. */
class TripStopServiceTest {

    /** Événements des applications clientes : simulés (réponse vide), vérifiés par les tests dédiés. */
    private final com.yowyob.fleet.application.service.integration.IntegrationEventRecorder events = org.mockito.Mockito.mock(com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.class, inv -> reactor.core.publisher.Mono.empty());


    TripStopR2dbcRepository stopRepo = Reactive.mock(TripStopR2dbcRepository.class);
    TripDetailR2dbcRepository detailRepo = Reactive.mock(TripDetailR2dbcRepository.class);
    TripR2dbcRepository tripRepo = Reactive.mock(TripR2dbcRepository.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    TripNotifier notifier = Reactive.mock(TripNotifier.class);
    FakeDb db = new FakeDb();
    TripStopService service;

    final List<TripStopEntity> stops = new ArrayList<>();
    final List<TripDetailEntity> lines = new ArrayList<>();
    final UUID manager = UUID.randomUUID();
    final UUID driver = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final TripEntity trip = new TripEntity();

    @BeforeEach
    void setUp() {
        service = new TripStopService(stopRepo, detailRepo, tripRepo, accessScope, db.client, notifier, events);
        trip.setId(UUID.randomUUID());
        trip.setDriverId(driver);
        trip.setFleetId(fleet);
        trip.setStatus("SCHEDULED");
        trip.setStartDate(LocalDate.now().plusDays(1));
        trip.setStartTime(LocalTime.of(8, 0));
        trip.setScheduledReturnDatetime(LocalDate.now().plusDays(1).atTime(18, 0));
        when(tripRepo.findById(trip.getId())).thenReturn(Mono.just(trip));
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(accessScope.assertTripFleetAccess(eq(driver), any())).thenReturn(Mono.error(TripException.forbidden()));
        when(stopRepo.findAllByTripIdOrderBySequence(trip.getId())).thenAnswer(inv -> Flux.defer(() ->
                Flux.fromIterable(stops.stream().sorted(Comparator.comparingInt(TripStopEntity::getSequence)).toList())));
        when(stopRepo.findByIdAndTripId(any(), eq(trip.getId()))).thenAnswer(inv -> Mono.justOrEmpty(
                stops.stream().filter(s -> s.getId().equals(inv.getArgument(0))).findFirst()));
        when(stopRepo.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(
                stops.stream().filter(s -> s.getId().equals(inv.getArgument(0))).findFirst()));
        when(stopRepo.save(any())).thenAnswer(inv -> {
            TripStopEntity s = inv.getArgument(0);
            if (!stops.contains(s)) stops.add(s);
            return Mono.just(s);
        });
        when(stopRepo.saveAll(anyIterable())).thenAnswer(inv -> {
            Iterable<TripStopEntity> all = inv.getArgument(0);
            all.forEach(s -> { if (!stops.contains(s)) stops.add(s); });
            return Flux.fromIterable(all);
        });
        when(detailRepo.findAllByTripIdOrderBySortOrder(trip.getId())).thenAnswer(inv -> Flux.defer(() -> Flux.fromIterable(lines)));
        when(detailRepo.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(
                lines.stream().filter(l -> l.getId().equals(inv.getArgument(0))).findFirst()));
        when(detailRepo.save(any())).thenAnswer(inv -> {
            TripDetailEntity d = inv.getArgument(0);
            if (!lines.contains(d)) lines.add(d);
            return Mono.just(d);
        });
        when(detailRepo.saveAll(anyIterable())).thenAnswer(inv -> {
            Iterable<TripDetailEntity> all = inv.getArgument(0);
            all.forEach(d -> { if (!lines.contains(d)) lines.add(d); });
            return Flux.fromIterable(all);
        });
    }

    private StopInput stop(String type, String location, LocalDateTime planned) {
        return new StopInput(type, location, BigDecimal.ONE, BigDecimal.TEN, " Paul ", "699000000", " ring ", planned);
    }

    private TripDetailInput line(int qty, Integer stopIndex) {
        return new TripDetailInput("CARGO", "boxes", qty, BigDecimal.ONE, null, stopIndex);
    }

    private void plan(int count) {
        List<StopInput> inputs = new ArrayList<>();
        for (int i = 0; i < count; i++) inputs.add(stop("DELIVERY", " Client " + i + " ", null));
        StepVerifier.create(service.persistPlan(trip, inputs, List.of(line(5, 0), line(3, null)))).verifyComplete();
    }

    private void depart() {
        trip.setStatus("DEPARTED");
        trip.setStartDate(LocalDate.now());
        trip.setStartTime(LocalTime.MIDNIGHT);
    }

    // ── Plan ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("Persisting a plan numbers the stops, assigns manifest lines and syncs the destination")
    void persistPlan() {
        plan(2);
        assertEquals(2, stops.size());
        assertEquals("Client 0", stops.get(0).getLocation());
        assertEquals("Paul", stops.get(0).getContactName());
        assertEquals(stops.get(0).getId(), lines.get(0).getStopId());
        assertEquals(stops.get(1).getId(), lines.get(1).getStopId(), "lines without stop go to the last stop");
        assertTrue(db.ran("SET destination_location"));
        StepVerifier.create(service.persistPlan(trip, List.of(stop("DELIVERY", "X", null)), List.of(line(1, 4))))
                .expectError(TripException.class).verify();
        StepVerifier.create(service.stopsOf(trip.getId())).assertNext(l -> assertEquals(2, l.size())).verifyComplete();
        StepVerifier.create(service.list(trip.getId(), driver)).expectNextCount(2).verifyComplete();
    }

    @Test
    @DisplayName("Adding a stop before departure shifts the following ones; after the tour it reopens the trip")
    void addStop() {
        plan(2);
        StepVerifier.create(service.add(trip.getId(), manager, new TripStopService.NewStopCommand(
                        stop("PICKUP", "Warehouse", null), 0, List.of(line(2, null)))))
                .assertNext(s -> assertEquals(1, s.sequence())).verifyComplete();
        assertEquals(3, stops.stream().filter(s -> s.getSequence() == 3).findFirst().orElseThrow().getSequence());
        verify(notifier).stopAdded(eq(trip), any(), eq(manager));
        trip.setStatus("ARRIVED");
        StepVerifier.create(service.add(trip.getId(), manager, new TripStopService.NewStopCommand(
                stop("DELIVERY", "Late client", null), null, null))).expectNextCount(1).verifyComplete();
        assertTrue(db.ran("SET status = 'DEPARTED', arrived_at = NULL"));
        trip.setStatus("COMPLETED");
        StepVerifier.create(service.add(trip.getId(), manager, new TripStopService.NewStopCommand(
                stop("DELIVERY", "x", null), null, null))).expectError(TripException.class).verify();
        StepVerifier.create(service.add(trip.getId(), driver, new TripStopService.NewStopCommand(
                stop("DELIVERY", "x", null), null, null))).expectError(TripException.class).verify();
    }

    @Test
    @DisplayName("Updating a pending stop changes its details; a served stop cannot change")
    void updateStop() {
        plan(1);
        TripStopEntity s = stops.get(0);
        StepVerifier.create(service.update(trip.getId(), s.getId(), manager, stop("PICKUP", " Depot B ", null)))
                .assertNext(x -> assertEquals("Depot B", x.location())).verifyComplete();
        s.setStatus("COMPLETED");
        StepVerifier.create(service.update(trip.getId(), s.getId(), manager, stop("PICKUP", "Depot C", null)))
                .expectError(TripException.class).verify();
        StepVerifier.create(service.update(trip.getId(), UUID.randomUUID(), manager, stop("PICKUP", "Depot C", null)))
                .expectError(TripException.class).verify();
    }

    @Test
    @DisplayName("Deleting keeps at least one stop and is only possible before departure")
    void deleteStop() {
        plan(2);
        UUID first = stops.get(0).getId();
        StepVerifier.create(service.delete(trip.getId(), UUID.randomUUID(), manager)).expectError(TripException.class).verify();
        StepVerifier.create(service.delete(trip.getId(), first, manager)).verifyComplete();
        verify(stopRepo).delete(argThat(s -> s.getId().equals(first)));
        assertTrue(db.ran("DELETE FROM fleet.trip_details WHERE stop_id"));
        assertTrue(db.ran("UPDATE fleet.trip_stops SET sequence"));
        stops.removeIf(s -> s.getId().equals(first));
        StepVerifier.create(service.delete(trip.getId(), stops.get(0).getId(), manager)).expectError(TripException.class).verify();
        depart();
        StepVerifier.create(service.delete(trip.getId(), stops.get(0).getId(), manager)).expectError(TripException.class).verify();
    }

    @Test
    @DisplayName("Reordering must be a permutation respecting planned arrival times")
    void reorder() {
        plan(2);
        TripStopEntity a = stops.get(0);
        TripStopEntity b = stops.get(1);
        StepVerifier.create(service.reorder(trip.getId(), manager, List.of(a.getId()))).expectError(TripException.class).verify();
        StepVerifier.create(service.reorder(trip.getId(), manager, List.of(b.getId(), a.getId())))
                .assertNext(l -> assertEquals(2, l.size())).verifyComplete();
        verify(notifier).updated(eq(trip), eq(manager), eq(List.of("ordre de passage des arrêts modifié")));
        a.setPlannedArrival(LocalDateTime.now().plusDays(1).withHour(9));
        b.setPlannedArrival(LocalDateTime.now().plusDays(1).withHour(10));
        StepVerifier.create(service.reorder(trip.getId(), manager, List.of(b.getId(), a.getId()))).expectError(TripException.class).verify();
        depart();
        StepVerifier.create(service.reorder(trip.getId(), manager, List.of(a.getId(), b.getId()))).expectError(TripException.class).verify();
    }

    @Test
    @DisplayName("Manifest lines are validated and editable only on a planned trip")
    void manifest() {
        plan(2);
        UUID stopId = stops.get(0).getId();
        assertThrows(TripException.class, () -> TripStopService.validateLine(new TripDetailInput(null, null, 1, null, null, null)));
        assertThrows(TripException.class, () -> TripStopService.validateLine(new TripDetailInput("ROCKET", null, 1, null, null, null)));
        assertThrows(TripException.class, () -> TripStopService.validateLine(new TripDetailInput("CARGO", null, 0, null, null, null)));
        assertThrows(TripException.class, () -> TripStopService.validateLine(new TripDetailInput("CARGO", null, 1, null, -1, null)));
        assertThrows(TripException.class, () -> TripStopService.validateLine(new TripDetailInput("CARGO", null, 1, new BigDecimal("-1"), null, null)));
        assertThrows(TripException.class, () -> TripStopService.validateLine(new TripDetailInput("CARGO", "x".repeat(256), 1, null, null, null)));
        StepVerifier.create(service.addLine(trip.getId(), stopId, manager, line(4, null))).verifyComplete();
        TripDetailEntity added = lines.get(lines.size() - 1);
        assertEquals(2, added.getSortOrder());
        StepVerifier.create(service.updateLine(trip.getId(), added.getId(), stops.get(1).getId(), manager,
                new TripDetailInput("PASSENGER", " ", 2, null, null, null))).verifyComplete();
        assertEquals("PASSENGER", added.getItemType());
        assertEquals(stops.get(1).getId(), added.getStopId());
        StepVerifier.create(service.updateLine(trip.getId(), added.getId(), null, manager, line(3, null))).verifyComplete();
        StepVerifier.create(service.deleteLine(trip.getId(), added.getId(), manager)).verifyComplete();
        verify(detailRepo).delete(added);
        StepVerifier.create(service.deleteLine(trip.getId(), UUID.randomUUID(), manager)).expectError(TripException.class).verify();
        depart();
        StepVerifier.create(service.addLine(trip.getId(), stopId, manager, line(4, null))).expectError(TripException.class).verify();
    }

    // ── Execution ──────────────────────────────────────────────────────

    @Test
    @DisplayName("Stops are served only after departure; arrival is recorded and late arrivals reported")
    void arrive() {
        plan(2);
        TripStopEntity s = stops.get(0);
        StepVerifier.create(service.arrive(trip.getId(), s.getId(), driver, null)).expectError(TripException.class).verify();
        depart();
        s.setPlannedArrival(LocalDateTime.now().minusHours(3));
        StepVerifier.create(service.arrive(trip.getId(), s.getId(), driver, null))
                .assertNext(x -> {
                    assertEquals("ARRIVED", x.status());
                    assertEquals("LATE", x.punctuality());
                })
                .verifyComplete();
        verify(notifier).lateArrival(eq(trip), eq(s), anyLong(), eq(driver));
        verify(events).record(List.of(new IntegrationEventRecorder.StopChange(trip.getId(), s.getId(), s.getSequence(),
                "ARRIVED", s.getArrivedAt(), null)));
        StepVerifier.create(service.arrive(trip.getId(), s.getId(), driver, null)).expectError(TripException.class).verify();
    }

    @Test
    @DisplayName("Completing a delivery needs a recipient and a FleetMan proof; shortages are reported")
    void complete() {
        plan(2);
        depart();
        TripStopEntity s = stops.get(0);
        TripDetailEntity l = lines.get(0);
        StepVerifier.create(service.complete(trip.getId(), s.getId(), driver, new TripStopService.CompleteCommand(
                null, null, "Paul", "http://evil/proof.jpg", null, null))).expectError(TripException.class).verify();
        StepVerifier.create(service.complete(trip.getId(), s.getId(), driver, new TripStopService.CompleteCommand(
                null, null, " ", null, null, null))).expectError(TripException.class).verify();
        StepVerifier.create(service.complete(trip.getId(), s.getId(), driver, new TripStopService.CompleteCommand(
                null, null, "Paul", null, null, List.of(new TripStopService.HandledLine(UUID.randomUUID(), 1, null)))))
                .expectError(TripException.class).verify();
        StepVerifier.create(service.complete(trip.getId(), s.getId(), driver, new TripStopService.CompleteCommand(
                        null, null, " Paul ", "/api/v1/files/p.jpg", " ok ",
                        List.of(new TripStopService.HandledLine(l.getId(), 3, "DAMAGED")))))
                .assertNext(x -> {
                    assertEquals("COMPLETED", x.status());
                    assertEquals("Paul", x.recipientName());
                })
                .verifyComplete();
        assertEquals(3, l.getDeliveredQuantity());
        assertEquals("DAMAGED", l.getShortageReason());
        verify(notifier).stopShortage(eq(trip), eq(s), eq(1), eq(driver));
        verify(events).record(List.of(new IntegrationEventRecorder.StopChange(trip.getId(), s.getId(), s.getSequence(),
                "COMPLETED", s.getCompletedAt(), null)));
    }

    @Test
    @DisplayName("Failing or skipping the last open stop closes the tour once")
    void failAndSkip() {
        plan(2);
        depart();
        TripStopEntity a = stops.get(0);
        TripStopEntity b = stops.get(1);
        assertThrows(TripException.class, () -> service.fail(trip.getId(), a.getId(), driver, "BORED", null));
        StepVerifier.create(service.fail(trip.getId(), a.getId(), driver, "ABSENT", " nobody "))
                .assertNext(x -> assertEquals("FAILED", x.status())).verifyComplete();
        assertEquals(0, lines.get(0).getDeliveredQuantity());
        verify(notifier).stopFailed(eq(trip), eq(a), eq(driver));
        StepVerifier.create(service.skip(trip.getId(), b.getId(), manager, " ")).expectError(TripException.class).verify();
        db.onUpdate("SET status = 'ARRIVED', arrived_at = :at", 1);
        StepVerifier.create(service.skip(trip.getId(), b.getId(), manager, "client cancelled"))
                .assertNext(x -> assertEquals("SKIPPED", x.status())).verifyComplete();
        verify(notifier).stopSkipped(eq(trip), eq(b), eq("client cancelled"), eq(manager));
        verify(notifier).tourDone(eq(trip), eq(0L), eq(2), eq(manager));
        // Événements : arrêt en échec (avec motif), arrêt passé, puis la mission « livraisons terminées ».
        verify(events).record(List.of(new IntegrationEventRecorder.StopChange(trip.getId(), a.getId(), a.getSequence(),
                "FAILED", a.getCompletedAt(), "ABSENT")));
        verify(events).record(List.of(new IntegrationEventRecorder.StopChange(trip.getId(), b.getId(), b.getSequence(),
                "SKIPPED", b.getCompletedAt(), "client cancelled")));
        verify(events).missionStatusChanged(trip.getId(), "DEPARTED", "ARRIVED", null);
    }

    @Test
    @DisplayName("Trip life-cycle hooks: complete or close remaining stops, pick a stop for a new line, move a single stop")
    void hooks() {
        plan(2);
        StepVerifier.create(service.stopForNewLine(trip.getId(), stops.get(1).getId())).expectNext(stops.get(1).getId()).verifyComplete();
        StepVerifier.create(service.stopForNewLine(trip.getId(), UUID.randomUUID())).expectNext(stops.get(0).getId()).verifyComplete();
        StepVerifier.create(service.moveSingleStop(trip.getId(), " Elsewhere ", null, null)).verifyComplete();
        assertNotEquals("Elsewhere", stops.get(0).getLocation(), "only a single-stop tour is moved");
        LocalDateTime at = LocalDateTime.now().minusMinutes(5);
        StepVerifier.create(service.completeRemaining(trip.getId(), at, "all good")).verifyComplete();
        assertTrue(stops.stream().allMatch(s -> "COMPLETED".equals(s.getStatus()) && "all good".equals(s.getNotes())));
        // Un seul lot d'événements pour tous les arrêts clos d'un coup.
        verify(events).record(argThat((java.util.List<? extends IntegrationEventRecorder.Change> l) -> l.size() == 2
                && l.stream().allMatch(c -> c instanceof IntegrationEventRecorder.StopChange sc && "COMPLETED".equals(sc.status()))));
        StepVerifier.create(service.stopForNewLine(trip.getId(), null)).expectNext(stops.get(1).getId()).verifyComplete();

        stops.clear();
        plan(1);
        StepVerifier.create(service.moveSingleStop(trip.getId(), " Elsewhere ", BigDecimal.ONE, BigDecimal.ONE)).verifyComplete();
        assertEquals("Elsewhere", stops.get(0).getLocation());
        StepVerifier.create(service.closeRemaining(trip.getId())).verifyComplete();
        assertEquals("SKIPPED", stops.get(0).getStatus());
    }
}
