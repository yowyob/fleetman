package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.DriverException;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.TripCrewMember;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase;
import com.yowyob.fleet.domain.ports.out.AssignmentPersistencePort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.ResourceLockPort;
import com.yowyob.fleet.domain.ports.out.TripCrewPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.TripR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Équipage du trajet : composition, contrôles du second chauffeur, places, retrait et départ. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TripCrewServiceTest {

    @Mock TripR2dbcRepository trips;
    @Mock VehicleLocalR2dbcRepository vehicles;
    @Mock DriverPersistencePort drivers;
    @Mock TripCrewPersistencePort crew;
    @Mock AccessScopeService accessScope;
    @Mock ResourceAvailabilityService availability;
    @Mock ManageTripUseCase tripUseCase;
    @Mock AssignmentPersistencePort assignments;
    @Mock ResourceLockPort lock;
    @Mock AppNotifier appNotifier;

    private TripCrewService service;
    private TripCrewGuard guard;

    private final UUID manager = UUID.randomUUID();
    private final UUID fleet = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();
    private final UUID principal = UUID.randomUUID();
    private final UUID coDriver = UUID.randomUUID();
    private TripEntity trip;

    @BeforeEach
    void setUp() {
        guard = new TripCrewGuard(availability, trips, assignments, drivers, crew, lock);
        TripCrewNotifier notifier = new TripCrewNotifier(appNotifier, crew);
        service = new TripCrewService(trips, vehicles, drivers, crew, guard, notifier, accessScope, availability, tripUseCase);

        trip = new TripEntity();
        trip.setId(UUID.randomUUID());
        trip.setTripCode("TRP-1");
        trip.setFleetId(fleet);
        trip.setVehicleId(vehicle);
        trip.setDriverId(principal);
        trip.setStatus("SCHEDULED");
        trip.setStartDate(LocalDate.of(2026, 12, 1));
        trip.setStartTime(LocalTime.of(8, 0));
        trip.setScheduledReturnDatetime(LocalDateTime.of(2026, 12, 1, 18, 0));

        when(trips.findById(trip.getId())).thenReturn(Mono.just(trip));
        when(accessScope.assertTripFleetAccess(eq(manager), any())).thenReturn(Mono.empty());
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(availability.assertFleetOperable(any())).thenReturn(Mono.empty());
        when(availability.assertDriverEngageable(any(), any(), any())).thenReturn(Mono.empty());
        when(availability.assertDriverPresent(any(), any(), any())).thenReturn(Mono.empty());
        when(availability.assertDriverFileCompliant(any(), any(), any())).thenReturn(Mono.empty());
        when(availability.assertDriverLicensed(any(), any(), any(), any())).thenReturn(Mono.empty());
        when(availability.driverIsCrewOnOverlappingTrip(any(), any(), any(), any())).thenReturn(Mono.just(false));
        when(trips.existsOverlappingTripForDriver(any(), any(), any(), any(), any())).thenReturn(Mono.just(false));
        when(assignments.findConflictingByDriver(any(), any(), any(), any())).thenReturn(Flux.empty());
        when(lock.lock(any())).thenReturn(Mono.empty());
        when(crew.findActiveByTrip(trip.getId())).thenReturn(Flux.empty());
        when(crew.seatCount(any())).thenReturn(Mono.empty());
        when(crew.passengerCount(any())).thenReturn(Mono.just(0));
        when(crew.identity(coDriver)).thenReturn(Mono.just(new TripCrewPersistencePort.Identity("Nana Ewodo", "699")));
        when(crew.insert(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(crew.markRemoved(any(), any(), any(), any(), any())).thenReturn(Mono.just(true));
        when(drivers.findById(coDriver)).thenReturn(Mono.just(new Driver(coDriver, fleet, "L2", "ACTIVE", null, null, null)));
        when(appNotifier.toUser(any(), any(), any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        when(appNotifier.toUsers(any(), any(), any(), any(), any(), any(), any())).thenReturn(Mono.empty());
    }

    private static String code(Throwable e) {
        return ((DomainException) e).getBusinessCode();
    }

    private TripCrewMember existing(String role, UUID driverId) {
        return new TripCrewMember(UUID.randomUUID(), trip.getId(), role, driverId, "Bella", "699", manager,
                LocalDateTime.now(), null, null, null);
    }

    @Test
    void addCoDriver_runsPrincipalChecks_andNotifiesHim() {
        StepVerifier.create(service.add(trip.getId(), manager, new TripCrewService.AddCommand("co_driver", coDriver, null, null)))
                .assertNext(m -> {
                    assertThat(m.role()).isEqualTo("CO_DRIVER");
                    assertThat(m.fullName()).isEqualTo("Nana Ewodo");
                    assertThat(m.addedBy()).isEqualTo(manager);
                })
                .verifyComplete();
        verify(availability).assertDriverLicensed(eq(coDriver), eq(vehicle), any(), any());
        verify(availability).assertDriverFileCompliant(eq(coDriver), any(), any());
        verify(lock).lock(coDriver);
        verify(appNotifier).toUser(eq(coDriver), eq(manager), any(), any(), any(), eq(TripCrewNotifier.CREW_ADDED), any());
    }

    @Test
    void addAssistantDriver_needsNoLicence() {
        StepVerifier.create(service.add(trip.getId(), manager, new TripCrewService.AddCommand("ASSISTANT", coDriver, null, null)))
                .expectNextCount(1).verifyComplete();
        verify(availability, never()).assertDriverLicensed(any(), any(), any(), any());
    }

    @Test
    void addCoDriver_withExpiredLicence_isRefusedAndNamed() {
        when(availability.assertDriverLicensed(eq(coDriver), any(), any(), any()))
                .thenReturn(Mono.error(DriverException.drivingLicenseExpired(LocalDate.of(2026, 12, 1))));
        StepVerifier.create(service.add(trip.getId(), manager, new TripCrewService.AddCommand("CO_DRIVER", coDriver, null, null)))
                .expectErrorSatisfies(e -> {
                    assertThat(code(e)).isEqualTo("CRW_914");
                    assertThat(e.getMessage()).contains("Nana Ewodo").contains("permis");
                })
                .verify();
        verify(crew, never()).insert(any());
    }

    @Test
    void addDriverBusyAsCrewElsewhere_isRefused() {
        when(availability.driverIsCrewOnOverlappingTrip(eq(coDriver), any(), any(), eq(trip.getId()))).thenReturn(Mono.just(true));
        StepVerifier.create(service.add(trip.getId(), manager, new TripCrewService.AddCommand("ASSISTANT", coDriver, null, null)))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("CRW_909"))
                .verify();
    }

    @Test
    void addDriverOnShift_isRefused() {
        when(assignments.findConflictingByDriver(eq(coDriver), any(), any(), any()))
                .thenReturn(Flux.just(new com.yowyob.fleet.domain.model.Assignment(UUID.randomUUID(), null, fleet, UUID.randomUUID(), coDriver,
                        LocalDateTime.of(2026, 12, 1, 7, 0), LocalDateTime.of(2026, 12, 1, 19, 0),
                        com.yowyob.fleet.domain.model.Assignment.Status.PENDING, null, null, null)));
        StepVerifier.create(service.add(trip.getId(), manager, new TripCrewService.AddCommand("ASSISTANT", coDriver, null, null)))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("CRW_909"))
                .verify();
    }

    @Test
    void addDriverOfAnotherFleet_isRefused() {
        when(drivers.findById(coDriver)).thenReturn(Mono.just(new Driver(coDriver, UUID.randomUUID(), "L2", "ACTIVE", null, null, null)));
        StepVerifier.create(service.add(trip.getId(), manager, new TripCrewService.AddCommand("CO_DRIVER", coDriver, null, null)))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("CRW_907"))
                .verify();
    }

    @Test
    void addExternalAssistant_needsNoChecks_andIsNotNotified() {
        StepVerifier.create(service.add(trip.getId(), manager,
                        new TripCrewService.AddCommand("ASSISTANT", null, " Paul  Mbarga ", "+237 699 11 22 33")))
                .assertNext(m -> {
                    assertThat(m.driverId()).isNull();
                    assertThat(m.fullName()).isEqualTo("Paul Mbarga");
                })
                .verifyComplete();
        verify(lock, never()).lock(any());
        verify(appNotifier, never()).toUser(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void seats_driverCrewAndPassengersMustFit() {
        when(crew.seatCount(vehicle)).thenReturn(Mono.just(3));
        when(crew.passengerCount(trip.getId())).thenReturn(Mono.just(1));
        when(crew.findActiveByTrip(trip.getId())).thenReturn(Flux.just(existing("ASSISTANT", null)));
        StepVerifier.create(service.add(trip.getId(), manager,
                        new TripCrewService.AddCommand("ASSISTANT", null, "Paul", "699112233")))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("CRW_910"))
                .verify();
    }

    @Test
    void add_onDepartedTrip_isRefused() {
        trip.setStatus("DEPARTED");
        StepVerifier.create(service.add(trip.getId(), manager, new TripCrewService.AddCommand("ASSISTANT", coDriver, null, null)))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("CRW_901"))
                .verify();
    }

    @Test
    void removeDuringTrip_needsReason_thenNotifies() {
        trip.setStatus("DEPARTED");
        TripCrewMember m = existing("CO_DRIVER", coDriver);
        when(crew.findActiveByTrip(trip.getId())).thenReturn(Flux.just(m));
        StepVerifier.create(service.remove(trip.getId(), m.id(), manager, " "))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("CRW_912"))
                .verify();
        StepVerifier.create(service.remove(trip.getId(), m.id(), manager, "malade")).verifyComplete();
        verify(crew).markRemoved(eq(trip.getId()), eq(m.id()), eq(manager), eq("malade"), any());
        verify(appNotifier).toUser(eq(coDriver), eq(manager), any(), any(), any(), eq(TripCrewNotifier.CREW_REMOVED), any());
    }

    @Test
    void departure_isBlockedWhenCoDriverNoLongerQualified() {
        when(crew.findActiveByTrip(trip.getId())).thenReturn(Flux.just(existing("CO_DRIVER", coDriver)));
        when(availability.assertDriverLicensed(eq(coDriver), any(), any(), any()))
                .thenReturn(Mono.error(DriverException.drivingLicenseExpired(LocalDate.of(2026, 12, 1))));
        LocalDateTime now = LocalDateTime.of(2026, 12, 1, 8, 0);
        StepVerifier.create(guard.assertReadyToDepart(trip, manager, now, now.plusHours(10)))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("CRW_916"))
                .verify();
    }

    @Test
    void departure_withoutCrew_runsNoCheck() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 1, 8, 0);
        StepVerifier.create(guard.assertReadyToDepart(trip, manager, now, now.plusHours(10))).verifyComplete();
        verify(drivers, never()).findById(any());
    }

    @Test
    void change_principalCannotBecomeACrewMember_andVehicleChangeRechecksCoDriver() {
        when(crew.findActiveByTrip(trip.getId())).thenReturn(Flux.just(existing("CO_DRIVER", coDriver)));
        StepVerifier.create(guard.assertStillValid(trip, manager, vehicle, coDriver, TripCrewGuard.start(trip), TripCrewGuard.end(trip)))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("CRW_908"))
                .verify();
        UUID other = UUID.randomUUID();
        StepVerifier.create(guard.assertStillValid(trip, manager, other, principal, TripCrewGuard.start(trip), TripCrewGuard.end(trip)))
                .verifyComplete();
        verify(availability).assertDriverLicensed(eq(coDriver), eq(other), any(), any());
    }

    @Test
    void list_isOpenToCrewMember_butNotToStrangers() {
        UUID stranger = UUID.randomUUID();
        when(crew.isActiveMember(trip.getId(), coDriver, false)).thenReturn(Mono.just(true));
        when(crew.isActiveMember(trip.getId(), stranger, false)).thenReturn(Mono.just(false));
        when(accessScope.assertTripFleetAccess(eq(stranger), any()))
                .thenReturn(Mono.error(new org.springframework.security.access.AccessDeniedException("no")));
        StepVerifier.create(service.list(trip.getId(), coDriver, false)).verifyComplete();
        StepVerifier.create(service.list(trip.getId(), stranger, false))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("CRW_917"))
                .verify();
    }

    @Test
    void cancellation_notifiesCrewDrivers() {
        when(crew.findActiveByTrip(trip.getId())).thenReturn(Flux.just(existing("CO_DRIVER", coDriver), existing("ASSISTANT", null)));
        StepVerifier.create(new TripCrewNotifier(appNotifier, crew).cancelled(trip, manager, "panne")).verifyComplete();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Collection<UUID>> ids = ArgumentCaptor.forClass(java.util.Collection.class);
        verify(appNotifier).toUsers(ids.capture(), eq(manager), any(), any(), any(), eq(TripNotifier.TRIP_CANCELLED), any());
        assertThat(ids.getValue()).containsExactly(coDriver);
    }
}
