package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.domain.model.KpiSnapshot;
import com.yowyob.fleet.domain.ports.in.KpiUseCase;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import com.yowyob.fleet.infrastructure.support.Tracked;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class KpiControllerTest {

    private final KpiUseCase kpis = mock(KpiUseCase.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final UUID me = UUID.randomUUID();
    private final UUID fleet = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();
    private final UUID driver = UUID.randomUUID();
    private final LocalDate from = LocalDate.of(2026, 1, 1);
    private final LocalDate to = LocalDate.of(2026, 3, 31);
    private final WebTestClient client = ControllerClient.bind(new KpiController(kpis, access), TestAuth.manager(me));

    private KpiSnapshot snapshot(boolean withValues) {
        BigDecimal v = withValues ? new BigDecimal("12.50") : null;
        return new KpiSnapshot(UUID.randomUUID(), fleet, KpiSnapshot.EntityType.FLEET, fleet, KpiSnapshot.PeriodType.MONTHLY,
                withValues ? from : null, withValues ? to : null, v, withValues ? 4 : null, v, v, v, v, v, v, v, v,
                withValues ? 1 : null, v, v, v, null);
    }

    @Test
    void fleetKpis_checkFleetAccessAndParsePeriodCaseInsensitively() {
        when(access.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(kpis.getLatestFleetKpi(fleet, KpiSnapshot.PeriodType.WEEKLY)).thenReturn(Mono.just(snapshot(true)));
        when(kpis.getFleetKpiHistory(fleet, KpiSnapshot.PeriodType.MONTHLY, from, to)).thenReturn(Flux.just(snapshot(true)));
        when(kpis.compareFleetKpi(fleet, KpiSnapshot.PeriodType.MONTHLY, from, to)).thenReturn(Mono.empty());
        when(kpis.getTopVehiclesByKm(fleet, KpiSnapshot.PeriodType.MONTHLY, 3)).thenReturn(Flux.just(snapshot(true)));
        when(kpis.getTopDriversByScore(fleet, KpiSnapshot.PeriodType.MONTHLY, 5)).thenReturn(Flux.empty());
        when(kpis.recalculateFleetKpi(fleet, KpiSnapshot.PeriodType.MONTHLY, from)).thenReturn(Mono.just(snapshot(true)));

        client.get().uri("/api/v1/kpis/fleet/{f}?period=weekly", fleet).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.totalTrips").isEqualTo(4);
        client.get().uri("/api/v1/kpis/fleet/{f}/history?from=2026-01-01&to=2026-03-31", fleet).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(1);
        client.get().uri("/api/v1/kpis/fleet/{f}/compare?period1Start=2026-01-01&period2Start=2026-03-31", fleet).exchange().expectStatus().isOk();
        client.get().uri("/api/v1/kpis/fleet/{f}/top-vehicles?limit=3", fleet).exchange().expectStatus().isOk();
        client.get().uri("/api/v1/kpis/fleet/{f}/top-drivers", fleet).exchange().expectStatus().isOk();
        client.post().uri("/api/v1/kpis/fleet/{f}/recalculate?periodStart=2026-01-01", fleet).exchange().expectStatus().isOk();
        verify(kpis).getLatestFleetKpi(fleet, KpiSnapshot.PeriodType.WEEKLY);
    }

    @Test
    void unknownPeriod_isRejected400() {
        client.get().uri("/api/v1/kpis/fleet/{f}?period=hourly", fleet).exchange().expectStatus().isBadRequest();
        verifyNoInteractions(kpis);
    }

    @Test
    void foreignFleet_isForbiddenAndNotComputed() {
        Tracked<KpiSnapshot> recalculated = Tracked.of(snapshot(true));
        when(access.assertFleetAccess(me, fleet)).thenReturn(Mono.error(new AccessDeniedException("x")));
        when(kpis.recalculateFleetKpi(any(), any(), any())).thenReturn(recalculated.mono());
        client.post().uri("/api/v1/kpis/fleet/{f}/recalculate?periodStart=2026-01-01", fleet).exchange().expectStatus().isForbidden();
        assertFalse(recalculated.wasSubscribed());
    }

    @Test
    void vehicleAndDriverKpis_checkTheirOwnScope() {
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.empty());
        when(kpis.getLatestVehicleKpi(eq(vehicle), any())).thenReturn(Mono.empty());
        when(kpis.getVehicleKpiHistory(eq(vehicle), any(), eq(from), eq(to))).thenReturn(Flux.empty());
        when(kpis.getLatestDriverKpi(eq(driver), any())).thenReturn(Mono.empty());
        client.get().uri("/api/v1/kpis/vehicle/{v}", vehicle).exchange().expectStatus().isOk();
        client.get().uri("/api/v1/kpis/vehicle/{v}/history?from=2026-01-01&to=2026-03-31", vehicle).exchange().expectStatus().isOk();
        client.get().uri("/api/v1/kpis/driver/{d}?period=YEARLY", driver).exchange().expectStatus().isOk();
        verify(access).assertDriverAccess(me, driver);
        verify(kpis).getLatestDriverKpi(driver, KpiSnapshot.PeriodType.YEARLY);
    }

    @Test
    void csvExports_includeHeaderRowsAndFilename() {
        when(access.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(kpis.getFleetKpiHistory(eq(fleet), any(), eq(from), eq(to))).thenReturn(Flux.just(snapshot(true), snapshot(false)));
        when(kpis.getVehicleKpiHistory(eq(vehicle), any(), eq(from), eq(to))).thenReturn(Flux.just(snapshot(false)));

        client.get().uri("/api/v1/kpis/fleet/{f}/export?from=2026-01-01&to=2026-03-31", fleet).exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Content-Disposition", "attachment; filename=\"kpis-" + fleet + "-MONTHLY.csv\"")
                .expectBody(String.class).value(csv -> {
                    assertTrue(csv.contains("Km totaux"));
                    assertTrue(csv.contains("12.50"));
                    assertTrue(csv.contains("MONTHLY"));
                });
        client.get().uri("/api/v1/kpis/vehicle/{v}/export?from=2026-01-01&to=2026-03-31", vehicle).exchange().expectStatus().isOk()
                .expectBody(String.class).value(csv -> assertTrue(csv.contains("Taux incidents/1000km")));
    }
}
