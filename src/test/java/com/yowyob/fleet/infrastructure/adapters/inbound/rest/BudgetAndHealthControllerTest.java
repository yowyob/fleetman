package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.BudgetTrackingService;
import com.yowyob.fleet.application.service.CompanyScopeService;
import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.domain.model.Budget;
import com.yowyob.fleet.domain.ports.in.ManageBudgetUseCase;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.domain.ports.out.ExternalGeofencePort;
import com.yowyob.fleet.domain.ports.out.StatisticsPort;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.FakeDatabaseClient;
import com.yowyob.fleet.infrastructure.support.StubExchange;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import com.yowyob.fleet.infrastructure.support.Tracked;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.connection.ReactiveRedisConnection;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BudgetAndHealthControllerTest {

    private final UUID me = UUID.randomUUID();
    private final UUID fleet = UUID.randomUUID();

    // ── BudgetController ──────────────────────────────────────────────────

    private final ManageBudgetUseCase budgets = mock(ManageBudgetUseCase.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final CompanyScopeService companyScope = mock(CompanyScopeService.class);
    private final BudgetTrackingService tracking = mock(BudgetTrackingService.class);
    private final WebTestClient budgetClient = ControllerClient.bind(
            new BudgetController(budgets, access, companyScope, tracking), TestAuth.manager(me));

    private Budget budget() {
        return new Budget(UUID.randomUUID(), Budget.BudgetScope.FLEET, fleet, me, LocalDate.of(2026, 11, 1),
                new BigDecimal("1000"), new BigDecimal("850"), Budget.AlertLevel.WARNING, true, false, null, null, null);
    }

    @Test
    void createBudget_checksTargetScopeFirst() {
        Tracked<Budget> created = Tracked.of(budget());
        when(budgets.createBudget(any())).thenReturn(created.mono());
        when(access.assertBudgetTarget(me, "FLEET", fleet)).thenReturn(Mono.error(new AccessDeniedException("no")));
        String body = "{\"scope\":\"FLEET\",\"entityId\":\"" + fleet + "\",\"budgetMonth\":\"2026-11-01\",\"amount\":1000}";
        budgetClient.post().uri("/api/v1/budget/budgets").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isForbidden();
        assertFalse(created.wasSubscribed());

        when(access.assertBudgetTarget(me, "FLEET", fleet)).thenReturn(Mono.empty());
        budgetClient.post().uri("/api/v1/budget/budgets").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isCreated().expectBody().jsonPath("$.entityId").isEqualTo(fleet.toString());
        budgetClient.post().uri("/api/v1/budget/budgets").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"amount\":0}").exchange().expectStatus().isBadRequest();
    }

    @Test
    void budgetReadsAndMutations_delegateAfterAccessChecks() {
        Budget b = budget();
        UUID id = b.getId();
        UUID vehicle = UUID.randomUUID();
        UUID company = UUID.randomUUID();
        when(access.assertBudgetAccess(me, id)).thenReturn(Mono.empty());
        when(access.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertBudgetTarget(me, "VEHICLE", vehicle)).thenReturn(Mono.empty());
        when(tracking.overview(me, LocalDate.of(2026, 11, 1), fleet)).thenReturn(Mono.empty());
        when(tracking.ledger(me, id)).thenReturn(Mono.empty());
        when(budgets.getAllByManager(me)).thenReturn(Flux.just(b));
        when(companyScope.requireOwnCompany(me)).thenReturn(Mono.just(company));
        when(budgets.getAllByCompany(company, null)).thenReturn(Flux.just(b));
        when(budgets.getById(id)).thenReturn(Mono.just(b));
        when(budgets.getByFleet(fleet)).thenReturn(Flux.just(b));
        when(budgets.getByVehicle(vehicle)).thenReturn(Flux.empty());
        when(budgets.getCurrentBudget(Budget.BudgetScope.FLEET, fleet)).thenReturn(Mono.just(b));
        when(budgets.getCurrentBudget(Budget.BudgetScope.VEHICLE, vehicle)).thenReturn(Mono.empty());
        when(budgets.getBudgetForMonth(eq(Budget.BudgetScope.VEHICLE), eq(vehicle), any())).thenReturn(Mono.empty());
        when(budgets.recalculateConsumed(id)).thenReturn(Mono.just(b));
        when(budgets.update(any(), eq(me))).thenReturn(Mono.just(b));
        when(budgets.delete(id, me)).thenReturn(Mono.empty());
        String base = "/api/v1/budget/budgets";

        budgetClient.get().uri(base + "/tracking?month=2026-11-01&fleetId={f}", fleet).exchange().expectStatus().isOk();
        budgetClient.get().uri(base + "/{id}/ledger", id).exchange().expectStatus().isOk();
        budgetClient.get().uri(base).exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(1);
        budgetClient.get().uri(base + "/company").exchange().expectStatus().isOk();
        budgetClient.get().uri(base + "/{id}", id).exchange().expectStatus().isOk();
        budgetClient.get().uri(base + "/fleet/{f}", fleet).exchange().expectStatus().isOk();
        budgetClient.get().uri(base + "/vehicle/{v}", vehicle).exchange().expectStatus().isOk();
        budgetClient.get().uri(base + "/current/fleet/{f}", fleet).exchange().expectStatus().isOk();
        budgetClient.get().uri(base + "/current/vehicle/{v}", vehicle).exchange().expectStatus().isOk();
        budgetClient.get().uri(base + "/month?scope=VEHICLE&entityId={v}&month=2026-11-01", vehicle).exchange().expectStatus().isOk();
        budgetClient.get().uri(base + "/{id}/status", id).exchange().expectStatus().isOk();
        budgetClient.post().uri(base + "/{id}/recalculate", id).exchange().expectStatus().isOk();
        budgetClient.put().uri(base + "/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"amount\":1200,\"notes\":\"raise\"}").exchange().expectStatus().isOk();
        budgetClient.delete().uri(base + "/{id}", id).exchange().expectStatus().isNoContent();
        ArgumentCaptor<ManageBudgetUseCase.UpdateBudgetCommand> u = ArgumentCaptor.forClass(ManageBudgetUseCase.UpdateBudgetCommand.class);
        verify(budgets).update(u.capture(), eq(me));
        assertEquals(new BigDecimal("1200"), u.getValue().amount());
    }

    // ── HealthCheckController ─────────────────────────────────────────────

    private final ReactiveRedisConnectionFactory redisFactory = mock(ReactiveRedisConnectionFactory.class);
    @SuppressWarnings("unchecked")
    private final ReactiveRedisTemplate<String, Object> redis = mock(ReactiveRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ReactiveValueOperations<String, Object> values = mock(ReactiveValueOperations.class);
    private final StatisticsPort stats = mock(StatisticsPort.class);
    private final AuthPort authPort = mock(AuthPort.class);
    private final ExternalGeofencePort geofence = mock(ExternalGeofencePort.class);

    private HealthCheckController health(FakeDatabaseClient db, StubExchange http) {
        HealthCheckController c = new HealthCheckController(db.client(), redisFactory, redis, stats, authPort, geofence,
                WebClient.builder().exchangeFunction(http));
        ReflectionTestUtils.setField(c, "sysUser", "sys");
        ReflectionTestUtils.setField(c, "sysPass", "pw");
        ReflectionTestUtils.setField(c, "authUrl", "http://auth.test");
        ReflectionTestUtils.setField(c, "vehicleUrl", "http://vehicle.test");
        ReflectionTestUtils.setField(c, "paymentUrl", "");
        ReflectionTestUtils.setField(c, "geofenceUrl", "http://geo.test");
        return c;
    }

    private void stubCounts() {
        when(stats.countFleetManagers()).thenReturn(Mono.just(3L));
        when(stats.countFleets()).thenReturn(Mono.just(4L));
        when(stats.countVehicles()).thenReturn(Mono.just(50L));
        when(stats.countDrivers()).thenReturn(Mono.just(60L));
        when(stats.countActiveAdmins()).thenReturn(Mono.just(2L));
    }

    @Test
    void publicStats_servedFromCacheOrComputedAndCached() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("fleet:stats:public")).thenReturn(Mono.just(Map.of("totalFleets", 9)));
        WebTestClient c = ControllerClient.bind(health(new FakeDatabaseClient(), new StubExchange()), null);
        c.get().uri("/api/v1/health/public-stats").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.totalFleets").isEqualTo(9);
        verify(stats, never()).countFleets();

        when(values.get("fleet:stats:public")).thenReturn(Mono.empty());
        when(values.set(eq("fleet:stats:public"), any(), any(Duration.class))).thenReturn(Mono.just(true));
        stubCounts();
        c.get().uri("/api/v1/health/public-stats").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.managedVehicles").isEqualTo(50).jsonPath("$.serviceStatus").isEqualTo("All systems operational");
    }

    @Test
    void publicStats_degradeWhenCacheWriteFails() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenReturn(Mono.empty());
        when(values.set(anyString(), any(), any(Duration.class))).thenReturn(Mono.error(new IllegalStateException("redis down")));
        stubCounts();
        ControllerClient.bind(health(new FakeDatabaseClient(), new StubExchange()), null)
                .get().uri("/api/v1/health/public-stats").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.serviceStatus").isEqualTo("Degraded").jsonPath("$.totalDrivers").isEqualTo(60);
    }

    @Test
    void diagnostic_reportsEachDependency() {
        when(authPort.login(any(), any())).thenReturn(Mono.just(new AuthPort.AuthResponse("tok", "r", null)));
        when(geofence.getSystemToken()).thenReturn(Mono.error(new IllegalStateException("geo down")));
        ReactiveRedisConnection conn = mock(ReactiveRedisConnection.class);
        when(redisFactory.getReactiveConnection()).thenReturn(conn);
        when(conn.ping()).thenReturn(Mono.error(new IllegalStateException("no redis")));
        FakeDatabaseClient db = new FakeDatabaseClient().rows("SELECT 1", List.of(FakeDatabaseClient.row("?column?", 1)));
        StubExchange http = new StubExchange()
                .on("GET /api/roles", HttpStatus.UNAUTHORIZED, "{}")
                .on("GET /vehicles", HttpStatus.INTERNAL_SERVER_ERROR, "{}")
                .on("GET /api/geofence/circles", HttpStatus.OK, "[]");

        // Called directly: binding the controller would re-run @Value injection with unresolved placeholders.
        Map<String, Object> report = health(db, http).getDeepDiagnostic().block();
        assertEquals("UP", report.get("local_db"));
        assertEquals("DOWN", report.get("local_redis"));
        assertEquals("UP", report.get("auth_service"));
        assertEquals("DOWN (500)", report.get("vehicle_service"));
        assertEquals("NOT_CONFIGURED", report.get("payment_service"));
        assertEquals("UP", report.get("geofence_engine"));
        assertEquals("Bearer tok", http.requests.get(0).headers().getFirst("Authorization"));
    }
}
