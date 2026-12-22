package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.MaintenancePlan;
import com.yowyob.fleet.domain.model.Schedule;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.MaintenancePlanEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.ScheduleEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FleetManagerR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FleetR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.MaintenancePlanR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.ScheduleR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.support.FakeDatabaseClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.yowyob.fleet.infrastructure.support.FakeDatabaseClient.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SchedulePlanStatisticsPersistenceAdapterTest {

    private final UUID fleet = UUID.randomUUID();
    private final UUID manager = UUID.randomUUID();
    private final LocalDate start = LocalDate.of(2026, 11, 9);

    // ── Schedules ─────────────────────────────────────────────────────────

    private final ScheduleR2dbcRepository schedules = mock(ScheduleR2dbcRepository.class);
    private final SchedulePersistenceAdapter scheduleAdapter = new SchedulePersistenceAdapter(schedules);

    private ScheduleEntity scheduleEntity() {
        ScheduleEntity e = new ScheduleEntity();
        e.setId(UUID.randomUUID());
        e.setFleetId(fleet);
        e.setManagerId(manager);
        e.setTitle("Week");
        e.setPeriodType("WEEKLY");
        e.setStartDate(start);
        e.setEndDate(start.plusDays(6));
        e.setStatus("PUBLISHED");
        return e;
    }

    @Test
    void schedule_saveAndQueries() {
        when(schedules.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        Schedule s = new Schedule(null, fleet, manager, "Week", Schedule.PeriodType.WEEKLY, start, start.plusDays(6),
                null, "n", null, manager);
        StepVerifier.create(scheduleAdapter.save(s))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals(s.getStatus(), out.getStatus());
                    assertNotNull(out.getCreatedAt());
                })
                .verifyComplete();
        ArgumentCaptor<ScheduleEntity> c = ArgumentCaptor.forClass(ScheduleEntity.class);
        verify(schedules).save(c.capture());
        assertTrue(c.getValue().isNew());

        ScheduleEntity e = scheduleEntity();
        when(schedules.findById(e.getId())).thenReturn(Mono.just(e));
        when(schedules.findAllByManagerId(manager)).thenReturn(Flux.just(e));
        when(schedules.findByFleetId(fleet)).thenReturn(Flux.just(e));
        when(schedules.findByPeriodAndManagerId(manager, start, start)).thenReturn(Flux.just(e));
        when(schedules.existsById(e.getId())).thenReturn(Mono.just(true));
        when(schedules.deleteById(e.getId())).thenReturn(Mono.empty());
        StepVerifier.create(scheduleAdapter.findById(e.getId()))
                .assertNext(x -> assertEquals(Schedule.Status.PUBLISHED, x.getStatus())).verifyComplete();
        StepVerifier.create(scheduleAdapter.findAllByManagerId(manager)).expectNextCount(1).verifyComplete();
        StepVerifier.create(scheduleAdapter.findAllByFleetId(fleet)).expectNextCount(1).verifyComplete();
        StepVerifier.create(scheduleAdapter.findByPeriod(manager, start, start)).expectNextCount(1).verifyComplete();
        StepVerifier.create(scheduleAdapter.existsById(e.getId())).expectNext(true).verifyComplete();
        StepVerifier.create(scheduleAdapter.deleteById(e.getId())).verifyComplete();
    }

    // ── Maintenance plans ─────────────────────────────────────────────────

    private final MaintenancePlanR2dbcRepository plans = mock(MaintenancePlanR2dbcRepository.class);
    private final MaintenancePlanPersistenceAdapter planAdapter = new MaintenancePlanPersistenceAdapter(plans);

    private MaintenancePlanEntity planEntity(String type, String scope) {
        MaintenancePlanEntity e = new MaintenancePlanEntity();
        e.setId(UUID.randomUUID());
        e.setMaintenanceType(type);
        e.setScope(scope);
        e.setFleetId(fleet);
        e.setManagerId(manager);
        e.setIntervalKm(10000);
        e.setActive(true);
        return e;
    }

    @Test
    void plan_saveFallbacksAndQueries() {
        when(plans.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        MaintenancePlan p = new MaintenancePlan(null, MaintenancePlan.MaintenanceType.OIL_CHANGE, MaintenancePlan.PlanScope.FLEET,
                fleet, null, manager, null, null, 10000, 180, 500, 15, true, null, null);
        StepVerifier.create(planAdapter.save(p))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals("OIL_CHANGE", out.getLabel());
                    assertEquals(180, out.getIntervalDays());
                })
                .verifyComplete();

        MaintenancePlanEntity weird = planEntity("WINDSHIELD", "REGION");
        when(plans.findById(weird.getId())).thenReturn(Mono.just(weird));
        StepVerifier.create(planAdapter.findById(weird.getId()))
                .assertNext(x -> {
                    assertEquals(MaintenancePlan.MaintenanceType.OTHER, x.getMaintenanceType());
                    assertEquals(MaintenancePlan.PlanScope.FLEET, x.getScope());
                })
                .verifyComplete();

        MaintenancePlanEntity e = planEntity("OIL_CHANGE", "FLEET");
        UUID vehicle = UUID.randomUUID();
        when(plans.findAll()).thenReturn(Flux.just(e));
        when(plans.findByFleetId(fleet)).thenReturn(Flux.just(e));
        when(plans.findByVehicleId(vehicle)).thenReturn(Flux.just(e));
        when(plans.findByManagerId(manager)).thenReturn(Flux.just(e));
        when(plans.findActiveByFleetId(fleet)).thenReturn(Flux.just(e));
        when(plans.findEffectivePlan(vehicle, fleet, "OIL_CHANGE")).thenReturn(Mono.just(e));
        when(plans.existsById(e.getId())).thenReturn(Mono.just(true));
        when(plans.deleteById(e.getId())).thenReturn(Mono.empty());
        for (Flux<MaintenancePlan> f : List.of(planAdapter.findAll(), planAdapter.findByFleetId(fleet),
                planAdapter.findByVehicleId(vehicle), planAdapter.findByManagerId(manager), planAdapter.findActiveByFleetId(fleet))) {
            StepVerifier.create(f).expectNextCount(1).verifyComplete();
        }
        StepVerifier.create(planAdapter.findEffectivePlan(vehicle, fleet, MaintenancePlan.MaintenanceType.OIL_CHANGE)).expectNextCount(1).verifyComplete();
        StepVerifier.create(planAdapter.existsById(e.getId())).expectNext(true).verifyComplete();
        StepVerifier.create(planAdapter.deleteById(e.getId())).verifyComplete();
    }

    // ── Statistics ────────────────────────────────────────────────────────

    @Test
    void statistics_countsAndTrends() {
        FleetManagerR2dbcRepository managers = mock(FleetManagerR2dbcRepository.class);
        FleetR2dbcRepository fleets = mock(FleetR2dbcRepository.class);
        VehicleLocalR2dbcRepository vehicles = mock(VehicleLocalR2dbcRepository.class);
        DriverR2dbcRepository drivers = mock(DriverR2dbcRepository.class);
        when(managers.count()).thenReturn(Mono.just(2L));
        when(fleets.count()).thenReturn(Mono.just(3L));
        when(vehicles.count()).thenReturn(Mono.just(40L));
        when(drivers.count()).thenReturn(Mono.just(50L));
        FakeDatabaseClient db = new FakeDatabaseClient()
                .rows("GROUP BY", List.of(row("day", LocalDate.of(2026, 11, 3), "cnt", 4L), row("day", "x", "cnt", "n/a")))
                .rows("fleet.fleet_managers", List.of(row("cnt", 5L)))
                .rows("FROM fleet.drivers", List.of(row("cnt", 7)))
                .rows("admin%@%", List.of(row("cnt", 1L)))
                .rows("FROM fleet.vehicles", List.of(row("cnt", "bad")));
        StatisticsPersistenceAdapter stats = new StatisticsPersistenceAdapter(managers, fleets, vehicles, drivers,
                mock(UserLocalR2dbcRepository.class), db.client());
        Instant since = Instant.parse("2026-11-01T00:00:00Z");

        StepVerifier.create(stats.countFleetManagers()).expectNext(2L).verifyComplete();
        StepVerifier.create(stats.countFleets()).expectNext(3L).verifyComplete();
        StepVerifier.create(stats.countVehicles()).expectNext(40L).verifyComplete();
        StepVerifier.create(stats.countDrivers()).expectNext(50L).verifyComplete();
        StepVerifier.create(stats.countActiveAdmins()).expectNext(1L).verifyComplete();
        StepVerifier.create(stats.countFleetManagersSince(since)).expectNext(5L).verifyComplete();
        StepVerifier.create(stats.countFleetsSince(since)).expectNext(0L).verifyComplete();
        StepVerifier.create(stats.countVehiclesSince(since)).expectNext(0L).verifyComplete();
        assertEquals(since, db.last().binds().get("since"));
        StepVerifier.create(stats.signupTrendSince(since))
                .assertNext(points -> {
                    assertEquals(2, points.size());
                    assertEquals(4L, points.get(0).count());
                    assertTrue(points.get(0).label().startsWith("3 nov"));
                    assertEquals("x", points.get(1).label());
                    assertEquals(0L, points.get(1).count());
                })
                .verifyComplete();
        StepVerifier.create(stats.userTypeDistributionSince(since))
                .assertNext(slices -> {
                    assertEquals(3, slices.size());
                    assertEquals(7L, slices.get(2).value());
                })
                .verifyComplete();
    }
}
