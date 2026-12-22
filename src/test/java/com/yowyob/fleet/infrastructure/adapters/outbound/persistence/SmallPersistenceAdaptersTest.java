package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.exception.AdminException;
import com.yowyob.fleet.domain.model.Fleet;
import com.yowyob.fleet.domain.model.GeofencePoint;
import com.yowyob.fleet.domain.model.NotificationSettings;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.CompanyEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.FleetEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.FleetManagerEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.NotificationSettingsEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.CompanyR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FleetManagerR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FleetR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.NotificationSettingsR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.PlatformAdminR2dbcRepository;
import com.yowyob.fleet.infrastructure.mappers.FleetMapperImpl;
import com.yowyob.fleet.infrastructure.support.FakeDatabaseClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.ReactiveListOperations;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SmallPersistenceAdaptersTest {

    private final UUID user = UUID.randomUUID();

    // ── Notification settings ─────────────────────────────────────────────

    @Test
    void notificationSettings_defaultsWhenMissingAndUpsertOnSave() {
        NotificationSettingsR2dbcRepository repo = mock(NotificationSettingsR2dbcRepository.class);
        NotificationSettingsR2dbcAdapter adapter = new NotificationSettingsR2dbcAdapter(repo);
        when(repo.findById(user)).thenReturn(Mono.empty());
        when(repo.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        StepVerifier.create(adapter.getSettings(user)).expectNext(NotificationSettings.defaults(user)).verifyComplete();

        StepVerifier.create(adapter.saveSettings(new NotificationSettings(user, true, false, true, false))).verifyComplete();
        ArgumentCaptor<NotificationSettingsEntity> c = ArgumentCaptor.forClass(NotificationSettingsEntity.class);
        verify(repo).save(c.capture());
        assertTrue(c.getValue().isNewEntity());
        assertTrue(c.getValue().isEnableEmail());
        assertFalse(c.getValue().isEnableSms());

        NotificationSettingsEntity existing = new NotificationSettingsEntity();
        existing.setUserId(user);
        existing.setEnableWhatsapp(true);
        when(repo.findById(user)).thenReturn(Mono.just(existing));
        StepVerifier.create(adapter.getSettings(user))
                .assertNext(s -> assertTrue(s.whatsappEnabled())).verifyComplete();
        StepVerifier.create(adapter.saveSettings(new NotificationSettings(user, false, true, false, false))).verifyComplete();
        assertFalse(existing.isNewEntity());
        assertTrue(existing.isEnableSms());
        assertFalse(existing.isEnableWhatsapp());
    }

    // ── Fleet manager profiles ────────────────────────────────────────────

    private final FleetManagerR2dbcRepository managers = mock(FleetManagerR2dbcRepository.class);
    private final PlatformAdminR2dbcRepository admins = mock(PlatformAdminR2dbcRepository.class);
    private final CompanyR2dbcRepository companies = mock(CompanyR2dbcRepository.class);
    private final FleetManagerPersistenceAdapter managerAdapter = new FleetManagerPersistenceAdapter(managers, admins, companies);
    private final UUID admin = UUID.randomUUID();

    @Test
    void createProfile_requiresAnExistingPlatformAdmin() {
        StepVerifier.create(managerAdapter.createProfile(user, "ACME", null)).expectError(AdminException.class).verify();
        when(admins.existsById(admin)).thenReturn(Mono.just(false));
        when(managers.findById(user)).thenReturn(Mono.empty());
        StepVerifier.create(managerAdapter.createProfile(user, "ACME", admin)).expectError(AdminException.class).verify();
        verify(managers, never()).save(any());
    }

    @Test
    void createProfile_createsOrUpdatesKeepingOriginalCreator() {
        when(admins.existsById(admin)).thenReturn(Mono.just(true));
        when(managers.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        when(managers.findById(user)).thenReturn(Mono.empty());
        StepVerifier.create(managerAdapter.createProfile(user, "ACME", admin)).verifyComplete();
        ArgumentCaptor<FleetManagerEntity> c = ArgumentCaptor.forClass(FleetManagerEntity.class);
        verify(managers).save(c.capture());
        assertEquals(admin, c.getValue().getCreatedByAdminId());

        UUID original = UUID.randomUUID();
        FleetManagerEntity existing = new FleetManagerEntity(user, "Old", original);
        when(managers.findById(user)).thenReturn(Mono.just(existing));
        StepVerifier.create(managerAdapter.createProfile(user, "New", admin)).verifyComplete();
        assertEquals("New", existing.getCompanyName());
        assertEquals(original, existing.getCreatedByAdminId());
    }

    @Test
    void companyName_prefersCompanyThenManagerProfile() {
        CompanyEntity company = new CompanyEntity();
        company.setName("Acme SARL");
        when(companies.findForUser(user)).thenReturn(Mono.just(company));
        when(managers.findById(user)).thenReturn(Mono.just(new FleetManagerEntity(user, "Legacy", admin)));
        StepVerifier.create(managerAdapter.getCompanyName(user)).expectNext("Acme SARL").verifyComplete();
        when(companies.findForUser(user)).thenReturn(Mono.empty());
        StepVerifier.create(managerAdapter.getCompanyName(user)).expectNext("Legacy").verifyComplete();
        when(managers.findById(user)).thenReturn(Mono.just(new FleetManagerEntity(user, null, admin)));
        StepVerifier.create(managerAdapter.getCompanyName(user)).expectNext("").verifyComplete();
    }

    // ── Fleets ────────────────────────────────────────────────────────────

    @Test
    void fleetAdapter_mapsThroughFleetMapper() {
        FleetR2dbcRepository fleets = mock(FleetR2dbcRepository.class);
        FleetPersistenceAdapter adapter = new FleetPersistenceAdapter(fleets, new FleetMapperImpl());
        UUID id = UUID.randomUUID();
        when(fleets.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        StepVerifier.create(adapter.save(new Fleet(id, user, "North", "+237", BigDecimal.TEN, Instant.now(), 3, null)))
                .assertNext(f -> {
                    assertEquals("North", f.name());
                    assertEquals(user, f.managerId());
                })
                .verifyComplete();
        FleetEntity e = new FleetEntity();
        e.setId(id);
        e.setName("South");
        when(fleets.findById(id)).thenReturn(Mono.just(e));
        when(fleets.findAll()).thenReturn(Flux.just(e, e));
        when(fleets.deleteById(id)).thenReturn(Mono.empty());
        when(fleets.existsByIdAndManagerId(id, user)).thenReturn(Mono.just(true));
        StepVerifier.create(adapter.findById(id)).assertNext(f -> assertEquals("South", f.name())).verifyComplete();
        StepVerifier.create(adapter.findAll()).expectNextCount(2).verifyComplete();
        StepVerifier.create(adapter.deleteById(id)).verifyComplete();
        StepVerifier.create(adapter.existsByIdAndManagerId(id, user)).expectNext(true).verifyComplete();
    }

    // ── Advisory locks and telemetry cache ────────────────────────────────

    @Test
    void resourceLock_locksDistinctKeysInSortedOrder() {
        FakeDatabaseClient db = new FakeDatabaseClient().rows("pg_advisory_xact_lock", List.of(FakeDatabaseClient.row("x", 1)));
        UUID a = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID b = UUID.fromString("00000000-0000-0000-0000-000000000001");
        StepVerifier.create(new PostgresResourceLockAdapter(db.client()).lock(a, null, b, a)).verifyComplete();
        assertEquals(2, db.executed.size());
        assertEquals("fleet-resource:" + b, db.executed.get(0).binds().get("key"));
        assertEquals("fleet-resource:" + a, db.executed.get(1).binds().get("key"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisTelemetry_appendsReadsAndClearsTripPath() {
        ReactiveRedisTemplate<String, Object> redis = mock(ReactiveRedisTemplate.class);
        ReactiveListOperations<String, Object> list = mock(ReactiveListOperations.class);
        UUID trip = UUID.randomUUID();
        String key = "trip:" + trip + ":path";
        when(redis.opsForList()).thenReturn(list);
        when(list.rightPush(eq(key), any())).thenReturn(Mono.just(1L));
        when(redis.expire(key, Duration.ofHours(24))).thenReturn(Mono.just(true));
        when(list.range(key, 0, -1)).thenReturn(Flux.just(new GeofencePoint(null, 3.8, 11.5, null)));
        when(redis.delete(key)).thenReturn(Mono.just(1L));
        RedisTelemetryAdapter adapter = new RedisTelemetryAdapter(redis);

        StepVerifier.create(adapter.addPoint(trip, 3.8, 11.5)).verifyComplete();
        StepVerifier.create(adapter.getTripPath(trip)).assertNext(p -> assertEquals(3.8, p.latitude())).verifyComplete();
        StepVerifier.create(adapter.clearTripPath(trip)).verifyComplete();
        verify(redis).expire(key, Duration.ofHours(24));
    }
}
