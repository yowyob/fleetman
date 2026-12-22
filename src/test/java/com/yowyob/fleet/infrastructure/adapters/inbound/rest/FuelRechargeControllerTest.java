package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.OperationFleetLookup;
import com.yowyob.fleet.application.service.OperationLookup;
import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.domain.model.FuelRecharge;
import com.yowyob.fleet.domain.ports.in.ManageFuelRechargeUseCase;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import com.yowyob.fleet.infrastructure.support.Tracked;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FuelRechargeControllerTest {

    private final ManageFuelRechargeUseCase recharges = mock(ManageFuelRechargeUseCase.class);
    private final OperationFleetLookup fleetLookup = mock(OperationFleetLookup.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final OperationLookup lookup = mock(OperationLookup.class);
    private final UUID me = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();
    private final UUID rechargeId = UUID.randomUUID();

    private WebTestClient client(Authentication auth) {
        return ControllerClient.bind(new FuelRechargeController(recharges, fleetLookup, access, lookup), auth);
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void lookups() {
        when(fleetLookup.attach(any(Flux.class), anyString(), any(), any())).thenAnswer(i -> i.getArgument(0));
        when(lookup.autoExpenses(any())).thenReturn(Mono.just(Map.of()));
    }

    private FuelRecharge recharge(LocalDateTime at) {
        return new FuelRecharge(rechargeId, new BigDecimal("40"), new BigDecimal("30000"), at, null,
                FuelRecharge.StationName.TOTAL, vehicle, "LT-1", null, null);
    }

    private String body(String station) {
        return "{\"quantity\":40,\"price\":30000,\"vehicleId\":\"" + vehicle + "\""
                + (station != null ? ",\"stationName\":\"" + station + "\"" : "") + "}";
    }

    @ParameterizedTest
    @CsvSource(value = {
            "TOTAL,TOTAL,",
            "shell,SHELL,",
            "Total Bastos,TOTAL,Total Bastos",
            "Station du coin,OTHER,Station du coin",
            "NULL,,"
    }, nullValues = "NULL")
    void managerCreate_normalizesStationBrandAndKeepsFreeLabel(String input, String expectedBrand, String expectedLabel) {
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(recharges.createFuelRecharge(any())).thenReturn(Mono.just(recharge(LocalDateTime.now())));
        client(TestAuth.manager(me)).post().uri("/api/v1/operations/fuel-recharges").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body(input)).exchange().expectStatus().isCreated()
                .expectBody().jsonPath("$.id").isEqualTo(rechargeId.toString());
        ArgumentCaptor<ManageFuelRechargeUseCase.CreateFuelRechargeCommand> c =
                ArgumentCaptor.forClass(ManageFuelRechargeUseCase.CreateFuelRechargeCommand.class);
        verify(recharges).createFuelRecharge(c.capture());
        assertEquals(expectedBrand == null ? null : FuelRecharge.StationName.valueOf(expectedBrand), c.getValue().stationName());
        assertEquals(expectedLabel, c.getValue().stationLabel());
        assertNull(c.getValue().driverId());
        assertEquals(me, c.getValue().actorId());
    }

    @Test
    void driverCreate_mustOperateVehicleAndIsRecordedAsDriver() {
        UUID local = UUID.randomUUID();
        when(access.assertDriverOperatesVehicle(me, vehicle)).thenReturn(Mono.empty());
        when(lookup.localUser(me)).thenReturn(Mono.just(local));
        when(recharges.createFuelRecharge(any())).thenReturn(Mono.just(recharge(LocalDateTime.now())));
        client(TestAuth.driver(me)).post().uri("/api/v1/operations/fuel-recharges").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body("TOTAL")).exchange().expectStatus().isCreated();
        ArgumentCaptor<ManageFuelRechargeUseCase.CreateFuelRechargeCommand> c =
                ArgumentCaptor.forClass(ManageFuelRechargeUseCase.CreateFuelRechargeCommand.class);
        verify(recharges).createFuelRecharge(c.capture());
        assertEquals(local, c.getValue().driverId());
        verify(access, never()).assertVehicleAccess(any(), any());
    }

    @Test
    void driverOnForeignVehicle_isForbidden() {
        when(access.assertDriverOperatesVehicle(me, vehicle)).thenReturn(Mono.error(new AccessDeniedException("no")));
        when(lookup.localUser(me)).thenReturn(Mono.just(UUID.randomUUID()));
        client(TestAuth.driver(me)).post().uri("/api/v1/operations/fuel-recharges").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body("TOTAL")).exchange().expectStatus().isForbidden();
        verify(recharges, never()).createFuelRecharge(any());
    }

    @Test
    void invalidQuantityOrPrice_isRejected() {
        client(TestAuth.manager(me)).post().uri("/api/v1/operations/fuel-recharges").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"quantity\":0,\"price\":-1}").exchange().expectStatus().isBadRequest();
    }

    @Test
    void listings_andStats() {
        UUID local = UUID.randomUUID();
        UUID driver = UUID.randomUUID();
        FuelRecharge older = recharge(LocalDateTime.of(2026, 1, 1, 8, 0));
        when(lookup.localUser(me)).thenReturn(Mono.just(local));
        when(recharges.getByDriverId(local)).thenReturn(Flux.just(older, recharge(null)));
        when(recharges.getAllByManager(me)).thenReturn(Flux.just(older));
        when(access.assertFuelRechargeAccess(me, rechargeId)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.empty());
        when(recharges.getById(rechargeId)).thenReturn(Mono.just(older));
        when(recharges.getByVehicleId(vehicle)).thenReturn(Flux.just(older));
        when(recharges.getByDriverId(driver)).thenReturn(Flux.empty());
        when(recharges.getByDateRange(any(), any(), any())).thenReturn(Flux.empty());
        when(recharges.getTotalQuantityByVehicleId(vehicle)).thenReturn(Mono.just(new BigDecimal("80")));
        when(recharges.getTotalCostByVehicleId(vehicle)).thenReturn(Mono.just(new BigDecimal("60000")));

        client(TestAuth.driver(me)).get().uri("/api/v1/operations/fuel-recharges/mine").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(2);
        WebTestClient c = client(TestAuth.manager(me));
        c.get().uri("/api/v1/operations/fuel-recharges").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/fuel-recharges/{id}", rechargeId).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/fuel-recharges/vehicle/{v}", vehicle).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/fuel-recharges/driver/{d}", driver).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/fuel-recharges/range?start=2026-01-01T00:00:00&end=2026-02-01T00:00:00").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/fuel-recharges/vehicle/{v}/stats", vehicle).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.totalQuantityLiters").isEqualTo(80).jsonPath("$.totalCost").isEqualTo(60000);
    }

    @Test
    void updateAndDelete_requireRechargeAccess() {
        Tracked<Void> deleted = Tracked.of(null);
        when(access.assertFuelRechargeAccess(me, rechargeId)).thenReturn(Mono.empty());
        when(recharges.update(any())).thenReturn(Mono.just(recharge(LocalDateTime.now())));
        WebTestClient c = client(TestAuth.manager(me));
        c.put().uri("/api/v1/operations/fuel-recharges/{id}", rechargeId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body("oilibya")).exchange().expectStatus().isOk();
        ArgumentCaptor<ManageFuelRechargeUseCase.UpdateFuelRechargeCommand> u =
                ArgumentCaptor.forClass(ManageFuelRechargeUseCase.UpdateFuelRechargeCommand.class);
        verify(recharges).update(u.capture());
        assertEquals(FuelRecharge.StationName.OILIBYA, u.getValue().stationName());

        when(access.assertFuelRechargeAccess(me, rechargeId)).thenReturn(Mono.error(new AccessDeniedException("no")));
        when(recharges.delete(rechargeId)).thenReturn(deleted.mono());
        c.delete().uri("/api/v1/operations/fuel-recharges/{id}", rechargeId).exchange().expectStatus().isForbidden();
        assertFalse(deleted.wasSubscribed());
    }
}
