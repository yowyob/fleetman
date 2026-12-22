package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.TripException;
import com.yowyob.fleet.domain.model.TripChecklistRules.Answer;
import com.yowyob.fleet.domain.ports.out.VehiclePersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripChecklistEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripChecklistItemEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripChecklistItemR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripChecklistR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Check-list avant départ : remplissage, décision sur défaut grave, contournement, garde du départ. */
class TripChecklistServiceTest {

    TripR2dbcRepository tripRepo = Reactive.mock(TripR2dbcRepository.class);
    TripChecklistR2dbcRepository checklistRepo = Reactive.mock(TripChecklistR2dbcRepository.class);
    TripChecklistItemR2dbcRepository itemRepo = Reactive.mock(TripChecklistItemR2dbcRepository.class);
    VehicleLocalR2dbcRepository vehicleRepo = Reactive.mock(VehicleLocalR2dbcRepository.class);
    com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleTypeR2dbcRepository typeRepo =
            Reactive.mock(com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleTypeR2dbcRepository.class);
    VehiclePersistencePort vehiclePersistence = Reactive.mock(VehiclePersistencePort.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    TripChecklistNotifier notifier = Reactive.mock(TripChecklistNotifier.class);
    IntegrationEventRecorder events = mock(IntegrationEventRecorder.class, inv -> Mono.empty());
    FakeDb db = new FakeDb();
    TripChecklistService service;

    final Map<UUID, TripEntity> trips = new HashMap<>();
    final Map<UUID, TripChecklistEntity> checklists = new HashMap<>();
    final List<TripChecklistItemEntity> items = new ArrayList<>();
    final UUID manager = UUID.randomUUID();
    final UUID driver = UUID.randomUUID();
    final UUID stranger = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID vehicleId = UUID.randomUUID();
    VehicleLocalEntity vehicle;

    @BeforeEach
    void setUp() {
        service = new TripChecklistService(tripRepo, checklistRepo, itemRepo, vehicleRepo, typeRepo, vehiclePersistence,
                accessScope, db.client, notifier, events);
        when(tripRepo.findById(any(UUID.class))).thenAnswer(inv -> Mono.justOrEmpty(trips.get(inv.<UUID>getArgument(0))));
        when(tripRepo.findAllById(anyIterable())).thenAnswer(inv -> {
            List<TripEntity> out = new ArrayList<>();
            for (Object id : (Iterable<?>) inv.getArgument(0)) if (trips.containsKey(id)) out.add(trips.get(id));
            return Flux.fromIterable(out);
        });
        when(tripRepo.existsInProgressTripForVehicle(any(), any())).thenReturn(Mono.just(false));
        when(checklistRepo.findByTripId(any())).thenAnswer(inv -> Mono.justOrEmpty(checklists.get(inv.<UUID>getArgument(0))));
        when(checklistRepo.findAllByTripIdIn(any())).thenAnswer(inv -> Flux.fromIterable(checklists.values()));
        when(checklistRepo.save(any())).thenAnswer(inv -> {
            TripChecklistEntity c = inv.getArgument(0);
            checklists.put(c.getTripId(), c);
            c.setNew(false);
            return Mono.just(c);
        });
        when(itemRepo.saveAll(anyIterable())).thenAnswer(inv -> {
            List<TripChecklistItemEntity> saved = new ArrayList<>();
            for (Object o : (Iterable<?>) inv.getArgument(0)) saved.add((TripChecklistItemEntity) o);
            items.addAll(saved);
            return Flux.fromIterable(saved);
        });
        when(itemRepo.deleteAllByChecklistId(any())).thenAnswer(inv -> {
            items.removeIf(i -> i.getChecklistId().equals(inv.getArgument(0)));
            return Mono.just(1);
        });
        when(itemRepo.findAllByChecklistIdOrderBySortOrder(any())).thenAnswer(inv ->
                Flux.fromIterable(items.stream().filter(i -> i.getChecklistId().equals(inv.getArgument(0))).toList()));
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.<UUID>getArgument(0)));
        when(accessScope.assertTripFleetAccess(any(), any())).thenAnswer(inv -> manager.equals(inv.getArgument(0))
                ? Mono.empty() : Mono.error(TripException.forbidden()));
        vehicle = new VehicleLocalEntity();
        vehicle.setId(vehicleId);
        vehicle.setStatus("AVAILABLE");
        when(vehicleRepo.findById(vehicleId)).thenReturn(Mono.just(vehicle));
    }

    private TripEntity trip(LocalDateTime plannedStart) {
        TripEntity t = new TripEntity();
        t.setId(UUID.randomUUID());
        t.setTripCode("TRJ-1");
        t.setStatus("SCHEDULED");
        t.setFleetId(fleet);
        t.setVehicleId(vehicleId);
        t.setDriverId(driver);
        t.setStartDate(plannedStart.toLocalDate());
        t.setStartTime(plannedStart.toLocalTime());
        trips.put(t.getId(), t);
        return t;
    }

    private TripEntity soon() {
        return trip(LocalDateTime.now().plusHours(2));
    }

    private static List<Answer> answers(String code, String status, String severity, String comment, String photo) {
        List<Answer> out = new ArrayList<>();
        for (var item : com.yowyob.fleet.domain.model.TripChecklistRules.ITEMS) {
            out.add(item.code().equals(code) ? new Answer(code, status, severity, comment, photo)
                    : new Answer(item.code(), "OK", null, null, null));
        }
        return out;
    }

    private static List<Answer> allOk() {
        return answers("TYRES", "OK", null, null, null);
    }

    private static List<Answer> majorBrakes() {
        return answers("BRAKES", "DEFECT", "MAJOR", "Pédale molle", "/api/v1/files/brakes.jpg");
    }

    private static void assertCode(Throwable e, String code) {
        assertThat(e).isInstanceOf(DomainException.class);
        assertThat(((DomainException) e).getBusinessCode()).isEqualTo(code);
    }

    @Test
    @DisplayName("Without a checklist the departure is refused and the card explains why")
    void missing_blocksDeparture() {
        TripEntity t = soon();
        StepVerifier.create(service.assertDepartureAllowed(t)).expectErrorSatisfies(e -> assertCode(e, "CHK_506")).verify();
        StepVerifier.create(service.get(t.getId(), driver)).assertNext(v -> {
            assertThat(v.state()).isEqualTo("MISSING");
            assertThat(v.departureAllowed()).isFalse();
            assertThat(v.blockCode()).isEqualTo("CHK_506");
            assertThat(v.canFill()).isTrue();
        }).verifyComplete();
    }

    @Test
    @DisplayName("The driver fills an all-OK checklist: departure allowed, no notification needed")
    void driver_ok() {
        TripEntity t = soon();
        StepVerifier.create(service.submit(t.getId(), driver, new TripChecklistService.SubmitCommand(allOk(), null)))
                .assertNext(v -> {
                    assertThat(v.state()).isEqualTo("OK");
                    assertThat(v.departureAllowed()).isTrue();
                    assertThat(v.checklist().filledByRole()).isEqualTo("DRIVER");
                    assertThat(v.checklist().items()).hasSize(12);
                    assertThat(v.checklist().valid()).isTrue();
                })
                .verifyComplete();
        StepVerifier.create(service.assertDepartureAllowed(t)).verifyComplete();
        verify(notifier).submitted(eq(t), any(), eq(List.of()), eq(driver));
    }

    @Test
    @DisplayName("Opening 12 h before the planned departure, scheduled trips only, crew only")
    void window_and_access() {
        TripEntity far = trip(LocalDateTime.now().plusHours(13));
        StepVerifier.create(service.submit(far.getId(), driver, new TripChecklistService.SubmitCommand(allOk(), null)))
                .expectErrorSatisfies(e -> assertCode(e, "CHK_501")).verify();
        TripEntity t = soon();
        StepVerifier.create(service.submit(t.getId(), stranger, new TripChecklistService.SubmitCommand(allOk(), null)))
                .expectErrorSatisfies(e -> assertCode(e, "CHK_514")).verify();
        StepVerifier.create(service.submit(t.getId(), driver, new TripChecklistService.SubmitCommand(allOk(),
                        LocalDateTime.now().minusHours(20))))
                .expectErrorSatisfies(e -> assertCode(e, "CHK_515")).verify();
        t.setStatus("DEPARTED");
        StepVerifier.create(service.submit(t.getId(), driver, new TripChecklistService.SubmitCommand(allOk(), null)))
                .expectErrorSatisfies(e -> assertCode(e, "CHK_502")).verify();
    }

    @Test
    @DisplayName("A major defect blocks the departure until the manager authorizes it with a reason")
    void major_authorized() {
        TripEntity t = soon();
        StepVerifier.create(service.submit(t.getId(), driver, new TripChecklistService.SubmitCommand(majorBrakes(), null)))
                .assertNext(v -> assertThat(v.state()).isEqualTo("MAJOR_PENDING")).verifyComplete();
        verify(notifier).submitted(eq(t), argThat(c -> "MAJOR_DEFECTS".equals(c.getResult())), any(), eq(driver));
        StepVerifier.create(service.assertDepartureAllowed(t)).expectErrorSatisfies(e -> assertCode(e, "CHK_507")).verify();
        // Ni le chauffeur ni un contournement ne lèvent un défaut grave.
        StepVerifier.create(service.decide(t.getId(), driver, "AUTHORIZED", "Je pars quand même"))
                .expectErrorSatisfies(e -> assertCode(e, "TRP_009")).verify();
        StepVerifier.create(service.waive(t.getId(), manager, "Urgence"))
                .expectErrorSatisfies(e -> assertCode(e, "CHK_511")).verify();
        StepVerifier.create(service.decide(t.getId(), manager, "AUTHORIZED", ""))
                .expectErrorSatisfies(e -> assertCode(e, "CHK_510")).verify();
        StepVerifier.create(service.decide(t.getId(), manager, "AUTHORIZED", "Garagiste consulté, trajet court"))
                .assertNext(v -> {
                    assertThat(v.state()).isEqualTo("AUTHORIZED");
                    assertThat(v.checklist().decidedBy()).isEqualTo(manager);
                })
                .verifyComplete();
        verify(notifier).decided(t, "AUTHORIZED", "Garagiste consulté, trajet court", manager);
        StepVerifier.create(service.assertDepartureAllowed(t)).verifyComplete();
        // Déjà décidé.
        StepVerifier.create(service.decide(t.getId(), manager, "VEHICLE_IMMOBILIZED", "Finalement non"))
                .expectErrorSatisfies(e -> assertCode(e, "CHK_509")).verify();
    }

    @Test
    @DisplayName("Immobilization goes through the vehicle life cycle; a new vehicle requires a new checklist")
    void major_immobilized_then_vehicleChange() {
        TripEntity t = soon();
        service.submit(t.getId(), driver, new TripChecklistService.SubmitCommand(majorBrakes(), null)).block();
        StepVerifier.create(service.decide(t.getId(), manager, "vehicle_immobilized", "Freins hors d'usage"))
                .assertNext(v -> assertThat(v.state()).isEqualTo("VEHICLE_IMMOBILIZED")).verifyComplete();
        verify(vehiclePersistence).updateLifecycle(eq(vehicleId), eq("IMMOBILIZED"),
                eq("Check-list avant départ TRJ-1 : Freins hors d'usage"), isNull(), isNull(), isNull(), isNull());
        verify(events).vehicleStatusChanged(eq(vehicleId), eq("AVAILABLE"), eq("IMMOBILIZED"), any());
        StepVerifier.create(service.assertDepartureAllowed(t)).expectErrorSatisfies(e -> assertCode(e, "CHK_508")).verify();

        t.setVehicleId(UUID.randomUUID());
        StepVerifier.create(service.get(t.getId(), manager)).assertNext(v -> {
            assertThat(v.state()).isEqualTo("OUTDATED");
            assertThat(v.checklist().valid()).isFalse();
        }).verifyComplete();
        StepVerifier.create(service.assertDepartureAllowed(t)).expectErrorSatisfies(e -> assertCode(e, "CHK_506")).verify();
    }

    @Test
    @DisplayName("A vehicle still on another trip cannot be immobilized")
    void immobilize_busyVehicle() {
        TripEntity t = soon();
        service.submit(t.getId(), driver, new TripChecklistService.SubmitCommand(majorBrakes(), null)).block();
        when(tripRepo.existsInProgressTripForVehicle(eq(vehicleId), any())).thenReturn(Mono.just(true));
        StepVerifier.create(service.decide(t.getId(), manager, "VEHICLE_IMMOBILIZED", "Freins"))
                .expectErrorSatisfies(e -> assertCode(e, "CHK_513")).verify();
        assertThat(checklists.get(t.getId()).getDecision()).isNull();
    }

    @Test
    @DisplayName("Refilling replaces the previous checklist and resets the decision; the manager can fill it instead")
    void refill_resetsDecision() {
        TripEntity t = soon();
        service.submit(t.getId(), driver, new TripChecklistService.SubmitCommand(majorBrakes(), null)).block();
        service.decide(t.getId(), manager, "AUTHORIZED", "Autorisé").block();
        StepVerifier.create(service.submit(t.getId(), manager, new TripChecklistService.SubmitCommand(
                        answers("CABIN_CLEAN", "DEFECT", "MINOR", "Tapis sales", null), null)))
                .assertNext(v -> {
                    assertThat(v.state()).isEqualTo("MINOR_DEFECTS");
                    assertThat(v.checklist().decision()).isNull();
                    assertThat(v.checklist().filledByRole()).isEqualTo("MANAGER");
                    assertThat(v.checklist().items()).hasSize(12);
                })
                .verifyComplete();
        assertThat(items).hasSize(12);
        verify(notifier).submitted(eq(t), any(), eq(List.of("propreté")), eq(manager));
    }

    @Test
    @DisplayName("The manager waives the checklist with a reason; the waiver is traced")
    void waiver() {
        TripEntity t = soon();
        StepVerifier.create(service.waive(t.getId(), manager, "")).expectErrorSatisfies(e -> assertCode(e, "CHK_510")).verify();
        StepVerifier.create(service.waive(t.getId(), driver, "Je suis pressé")).expectErrorSatisfies(e -> assertCode(e, "TRP_009")).verify();
        db.on("checklist_waived_at IS NOT NULL", row("checklist_waived_by", manager,
                "checklist_waived_at", LocalDateTime.now(), "checklist_waived_reason", "Contrôle fait au dépôt", "id", t.getId()));
        StepVerifier.create(service.waive(t.getId(), manager, "Contrôle fait au dépôt"))
                .assertNext(v -> {
                    assertThat(v.state()).isEqualTo("WAIVED");
                    assertThat(v.departureAllowed()).isTrue();
                    assertThat(v.waiver().reason()).isEqualTo("Contrôle fait au dépôt");
                })
                .verifyComplete();
        assertThat(db.last("checklist_waived_by = :by").bindings()).containsEntry("by", manager).containsEntry("id", t.getId());
        verify(notifier).waived(t, "Contrôle fait au dépôt", manager);
        StepVerifier.create(service.assertDepartureAllowed(t)).verifyComplete();
    }

    @Test
    @DisplayName("List indicator: only scheduled trips the manager can see")
    void states() {
        TripEntity a = soon();
        TripEntity b = soon();
        TripEntity done = soon();
        done.setStatus("COMPLETED");
        service.submit(b.getId(), driver, new TripChecklistService.SubmitCommand(majorBrakes(), null)).block();
        StepVerifier.create(service.states(List.of(a.getId(), b.getId(), done.getId()), manager).collectList())
                .assertNext(list -> {
                    assertThat(list).extracting(TripChecklistService.StateSummary::tripId).containsExactly(a.getId(), b.getId());
                    assertThat(list).extracting(TripChecklistService.StateSummary::state).containsExactly("MISSING", "MAJOR_PENDING");
                })
                .verifyComplete();
        StepVerifier.create(service.states(List.of(a.getId()), stranger)).verifyComplete();
    }
}
