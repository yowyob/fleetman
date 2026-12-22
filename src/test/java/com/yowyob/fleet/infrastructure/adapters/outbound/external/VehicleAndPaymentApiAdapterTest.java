package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.ports.out.ExternalVehiclePort.VehicleRemoteContext;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.VehicleRequest;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.VehicleApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.dto.VehicleExternalResponse;
import com.yowyob.fleet.infrastructure.support.StubExchange;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VehicleAndPaymentApiAdapterTest {

    // ── Legacy vehicle service ────────────────────────────────────────────

    private final VehicleApiClient api = mock(VehicleApiClient.class);
    private final VehicleApiAdapter vehicles = new VehicleApiAdapter(api, WebClient.builder());
    private final UUID id = UUID.randomUUID();

    private VehicleExternalResponse remote() {
        VehicleExternalResponse r = mock(VehicleExternalResponse.class);
        when(r.vehicleId()).thenReturn(id);
        when(r.registrationNumber()).thenReturn("LT-1");
        when(r.brand()).thenReturn("Toyota");
        return r;
    }

    @Test
    void vehicleCrud_translatesFieldsAndAddsBearer() {
        VehicleRequest req = mock(VehicleRequest.class);
        when(req.licensePlate()).thenReturn("LT-1");
        when(req.tankCapacity()).thenReturn(70.0);
        VehicleExternalResponse r = remote();
        when(api.getById(id, "Bearer t")).thenReturn(Mono.just(r));
        when(api.createSimplified(any(), eq("Bearer t"))).thenReturn(Mono.just(r));
        when(api.updateFull(eq(id), any(), eq("Bearer t"))).thenReturn(Mono.just(r));
        when(api.updatePartial(eq(id), any(), eq("Bearer t"))).thenReturn(Mono.just(r));
        when(api.delete(id, "Bearer t")).thenReturn(Mono.empty());

        StepVerifier.create(vehicles.getExternalVehicleInfo(id, "t"))
                .assertNext(v -> {
                    assertEquals("LT-1", v.licensePlate());
                    assertEquals("AVAILABLE", v.status());
                })
                .verifyComplete();
        StepVerifier.create(vehicles.createRemoteVehicle(req, "Bearer t", "Toyota", "Hilux", "DIESEL", "MANUAL", "white",
                VehicleRemoteContext.empty())).expectNextCount(1).verifyComplete();
        StepVerifier.create(vehicles.updateRemoteVehicle(id, req, "t", "Toyota", "Hilux", "DIESEL", "MANUAL", "white",
                VehicleRemoteContext.empty())).expectNextCount(1).verifyComplete();
        StepVerifier.create(vehicles.patchRemoteVehicle(id, Map.of("brand", "Nissan", "model", "Patrol",
                "licensePlate", "LT-2", "color", "red"), "t")).expectNextCount(1).verifyComplete();
        StepVerifier.create(vehicles.deleteRemoteVehicle(id, "t")).verifyComplete();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> patch = ArgumentCaptor.forClass(Map.class);
        verify(api).updatePartial(eq(id), patch.capture(), eq("Bearer t"));
        assertEquals(Map.of("makeName", "Nissan", "modelName", "Patrol", "registrationNumber", "LT-2", "color", "red"),
                patch.getValue());
    }

    @Test
    void vehicleLookupImagesAndDocuments() {
        when(api.getById(any(), anyString())).thenReturn(Mono.error(new IllegalStateException("down")));
        StepVerifier.create(vehicles.getExternalVehicleInfo(id, "t")).verifyComplete();
        when(api.getImages(id, "Bearer t")).thenReturn(Flux.just(Map.of("imagePath", "/a.png")));
        when(api.deleteImage("img", "Bearer t")).thenReturn(Mono.empty());
        when(api.getLookupList("brands", "Bearer t")).thenReturn(Flux.just(Map.of("id", "1")));
        when(api.deleteSerialDoc(id, "Bearer t")).thenReturn(Mono.empty());
        when(api.deleteRegistrationDoc(id, "Bearer t")).thenReturn(Mono.empty());
        StepVerifier.create(vehicles.getImages(id, "t")).expectNext("/a.png").verifyComplete();
        StepVerifier.create(vehicles.deleteImage("img", "t")).verifyComplete();
        StepVerifier.create(vehicles.getReferenceData("brands", "t")).expectNextCount(1).verifyComplete();
        StepVerifier.create(vehicles.deleteDocument(id, "serial", "t")).verifyComplete();
        StepVerifier.create(vehicles.deleteDocument(id, "registration", "t")).verifyComplete();
        StepVerifier.create(vehicles.assignDriverRemote(id, UUID.randomUUID(), "t")).verifyComplete();
        verify(api).deleteSerialDoc(id, "Bearer t");
        verify(api).deleteRegistrationDoc(id, "Bearer t");
    }

    // ── Payment wallets ───────────────────────────────────────────────────

    private final UUID owner = UUID.randomUUID();
    private final UUID wallet = UUID.randomUUID();

    private String walletJson(String balance) {
        return "{\"id\":\"" + wallet + "\",\"ownerId\":\"" + owner + "\",\"ownerName\":\"Ann\",\"balance\":" + balance + "}";
    }

    @Test
    void balance_defaultsToZeroWhenWalletMissingOrServiceFails() {
        StubExchange ok = new StubExchange().on("GET /api/v1/wallets/owner/", HttpStatus.OK, walletJson("1500"));
        StepVerifier.create(new PaymentApiAdapter(ok.webClient()).getBalance(owner, null))
                .expectNext(new BigDecimal("1500")).verifyComplete();
        StubExchange missing = new StubExchange().on("GET /api/v1/wallets/owner/", HttpStatus.NOT_FOUND, "{}");
        StepVerifier.create(new PaymentApiAdapter(missing.webClient()).getBalance(owner, null))
                .expectNext(BigDecimal.ZERO).verifyComplete();
        StubExchange broken = new StubExchange().on("GET /api/v1/wallets/owner/", HttpStatus.INTERNAL_SERVER_ERROR, "{}");
        StepVerifier.create(new PaymentApiAdapter(broken.webClient()).getBalance(owner, null))
                .expectNext(BigDecimal.ZERO).verifyComplete();
    }

    @Test
    void initializeWallet_createsWalletOnlyWhenMissing() {
        StubExchange existing = new StubExchange().on("GET /api/v1/wallets/owner/", HttpStatus.OK, walletJson("0"));
        StepVerifier.create(new PaymentApiAdapter(existing.webClient()).initializeWallet(owner, "Ann", null))
                .assertNext(w -> assertEquals(wallet, w.id())).verifyComplete();
        assertEquals(1, existing.requests.size());

        StubExchange missing = new StubExchange()
                .on("GET /api/v1/wallets/owner/", HttpStatus.NOT_FOUND, "{}")
                .on("POST /api/v1/wallets", HttpStatus.OK, walletJson("0"));
        StepVerifier.create(new PaymentApiAdapter(missing.webClient()).initializeWallet(owner, "Ann", null))
                .expectNextCount(1).verifyComplete();
        assertEquals("POST", missing.last().method().name());

        StubExchange forbidden = new StubExchange().on("GET /api/v1/wallets/owner/", HttpStatus.FORBIDDEN, "{}");
        StepVerifier.create(new PaymentApiAdapter(forbidden.webClient()).initializeWallet(owner, "Ann", null))
                .expectError(WebClientResponseException.Forbidden.class).verify();
    }

    @Test
    void debitAndCredit_postToTheirEndpoints() {
        UUID tx = UUID.randomUUID();
        String txJson = "{\"id\":\"" + tx + "\",\"walletId\":\"" + wallet + "\",\"amount\":10,\"type\":\"PAYMENT\",\"status\":\"OK\"}";
        StubExchange http = new StubExchange()
                .on("GET /api/v1/wallets/owner/", HttpStatus.OK, walletJson("100"))
                .on("POST /api/v1/transactions", HttpStatus.OK, txJson);
        PaymentApiAdapter payments = new PaymentApiAdapter(http.webClient());
        StepVerifier.create(payments.debitWallet(owner, BigDecimal.TEN, null)).expectNext(tx).verifyComplete();
        assertTrue(http.last().url().getPath().endsWith("/api/v1/transactions/payment"));
        StepVerifier.create(payments.creditWallet(owner, BigDecimal.TEN, null)).expectNext(tx).verifyComplete();
        assertTrue(http.last().url().getPath().endsWith("/api/v1/transactions"));
    }
}
