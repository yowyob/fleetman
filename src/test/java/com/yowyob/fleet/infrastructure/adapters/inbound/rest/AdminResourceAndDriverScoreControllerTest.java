package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.application.service.VehicleResourceService;
import com.yowyob.fleet.application.service.VehicleTypeService;
import com.yowyob.fleet.domain.model.DriverScore;
import com.yowyob.fleet.domain.ports.in.ComputeDriverScoreUseCase;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminResourceAndDriverScoreControllerTest {

    /** Every reactive method answers an empty publisher. */
    private static final Answer<Object> EMPTY = inv -> {
        Class<?> type = inv.getMethod().getReturnType();
        if (type == Flux.class) return Flux.empty();
        if (type == Mono.class) return Mono.empty();
        return null;
    };

    // ── Admin reference data ──────────────────────────────────────────────

    private final VehicleTypeService types = mock(VehicleTypeService.class, EMPTY);
    private final VehicleResourceService resources = mock(VehicleResourceService.class, EMPTY);
    private final WebTestClient admin = ControllerClient.bind(new AdminResourceController(types, resources),
            TestAuth.admin(UUID.randomUUID()));

    @ParameterizedTest
    @ValueSource(strings = {"vehicle-types", "manufacturers", "brands", "models", "sizes", "usages", "fuels",
            "transmissions", "colors"})
    void referenceDataCrud_routesEveryResource(String resource) {
        String base = "/api/v1/admin/resources/" + resource;
        UUID id = UUID.randomUUID();
        String body = "{\"name\":\"X\",\"code\":\"X\"}";
        admin.post().uri(base).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isCreated();
        admin.get().uri(base).exchange().expectStatus().isOk();
        admin.get().uri(base + "/{id}", id).exchange().expectStatus().isOk();
        admin.put().uri(base + "/{id}", id).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isOk();
        admin.delete().uri(base + "/{id}", id).exchange().expectStatus().isNoContent();
    }

    @Test
    void referenceData_delegatesToTheRightService() {
        UUID id = UUID.randomUUID();
        admin.delete().uri("/api/v1/admin/resources/brands/{id}", id).exchange().expectStatus().isNoContent();
        admin.get().uri("/api/v1/admin/resources/vehicle-types/{id}", id).exchange().expectStatus().isOk();
        verify(resources).deleteBrd(id);
        verify(types).getTypeById(id);
    }

    // ── Driver scoring ────────────────────────────────────────────────────

    private final ComputeDriverScoreUseCase scoring = mock(ComputeDriverScoreUseCase.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final UUID me = UUID.randomUUID();
    private final UUID driver = UUID.randomUUID();
    private final UUID fleet = UUID.randomUUID();
    private final WebTestClient scores = ControllerClient.bind(new DriverScoreController(scoring, access), TestAuth.manager(me));

    private DriverScore score() {
        return new DriverScore(UUID.randomUUID(), driver, fleet, me, DriverScore.PeriodType.MONTHLY, LocalDate.of(2026, 10, 1),
                LocalDate.of(2026, 10, 31), 0, 12, BigDecimal.TEN, BigDecimal.TEN, new BigDecimal("100"), 0, 10, 0,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("88"),
                DriverScore.ScoreBadge.GOOD, null);
    }

    @Test
    void driverScores_requireDriverOrFleetScope() {
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.empty());
        when(access.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(scoring.getLatestScore(driver, DriverScore.PeriodType.WEEKLY)).thenReturn(Mono.just(score()));
        when(scoring.getScoreHistory(eq(driver), any(), any(), any())).thenReturn(Flux.just(score()));
        when(scoring.getFleetScores(fleet, DriverScore.PeriodType.MONTHLY)).thenReturn(Flux.just(score()));
        when(scoring.getTopDrivers(eq(fleet), any(), anyInt())).thenReturn(Flux.empty());
        when(scoring.getBottomDrivers(eq(fleet), any(), anyInt())).thenReturn(Flux.empty());
        when(scoring.getFleetScoreSummary(eq(fleet), any())).thenReturn(Mono.empty());
        when(scoring.calculateScore(eq(driver), any(), any())).thenReturn(Mono.just(score()));
        when(scoring.calculateFleetScores(eq(fleet), any(), any())).thenReturn(Flux.just(score()));
        String base = "/api/v1/scoring";

        scores.get().uri(base + "/drivers/{d}/latest?periodType=WEEKLY", driver).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.driverId").isEqualTo(driver.toString());
        scores.get().uri(base + "/drivers/{d}/history?from=2026-01-01&to=2026-10-31", driver).exchange().expectStatus().isOk();
        scores.get().uri(base + "/fleets/{f}/scores", fleet).exchange().expectStatus().isOk();
        scores.get().uri(base + "/fleets/{f}/top?limit=3", fleet).exchange().expectStatus().isOk();
        scores.get().uri(base + "/fleets/{f}/bottom", fleet).exchange().expectStatus().isOk();
        scores.get().uri(base + "/fleets/{f}/summary", fleet).exchange().expectStatus().isOk();
        scores.post().uri(base + "/drivers/{d}/calculate", driver).exchange().expectStatus().isOk();
        scores.post().uri(base + "/drivers/{d}/calculate?periodType=WEEKLY", driver).exchange().expectStatus().isOk();
        scores.post().uri(base + "/fleets/{f}/calculate?periodStart=2026-10-01", fleet).exchange().expectStatus().isOk();
        verify(scoring).getTopDrivers(fleet, DriverScore.PeriodType.MONTHLY, 3);
        verify(scoring).calculateScore(driver, DriverScore.PeriodType.MONTHLY, LocalDate.now().withDayOfMonth(1));
        verify(scoring).calculateScore(driver, DriverScore.PeriodType.WEEKLY, LocalDate.now().with(DayOfWeek.MONDAY));
        verify(scoring).calculateFleetScores(fleet, DriverScore.PeriodType.MONTHLY, LocalDate.of(2026, 10, 1));
    }

    @Test
    void scoreById_isHiddenWhenDriverOutOfScope() {
        DriverScore s = score();
        when(scoring.getScoreById(s.getId())).thenReturn(Mono.just(s));
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.error(new AccessDeniedException("no")));
        scores.get().uri("/api/v1/scoring/scores/{id}", s.getId()).exchange().expectStatus().isForbidden();
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.empty());
        scores.get().uri("/api/v1/scoring/scores/{id}", s.getId()).exchange().expectStatus().isOk();
        scores.get().uri("/api/v1/scoring/drivers/{d}/latest?periodType=DAILY", driver).exchange().expectStatus().isBadRequest();
        verify(scoring, never()).getLatestScore(any(), eq(null));
    }
}
