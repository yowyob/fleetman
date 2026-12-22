package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.ports.out.ExternalVehiclePort.VehicleRemoteContext;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.VehicleRequest;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.ApiResponse;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelOrganizationApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelResourceApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelResourceApiClient.MaterialResourceResponse;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DriverEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.VehicleLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.config.KernelTokenHolder;
import com.yowyob.fleet.infrastructure.support.PassThroughCircuitBreaker;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KernelResourceAdapterTest {

    private final KernelResourceApiClient resources = mock(KernelResourceApiClient.class);
    private final KernelOrganizationApiClient organizations = mock(KernelOrganizationApiClient.class);
    private final VehicleLocalR2dbcRepository vehicles = mock(VehicleLocalR2dbcRepository.class);
    private final DriverR2dbcRepository drivers = mock(DriverR2dbcRepository.class);
    private final UserLocalR2dbcRepository users = mock(UserLocalR2dbcRepository.class);
    private final KernelTokenHolder tokens = mock(KernelTokenHolder.class);
    private final UUID org = UUID.randomUUID();
    private final KernelResourceAdapter adapter = new KernelResourceAdapter(resources, organizations, vehicles, drivers,
            users, tokens, PassThroughCircuitBreaker.kernelCallSupport(), "tenant", org);
    private final UUID vehicleId = UUID.randomUUID();
    private final UUID resourceId = UUID.randomUUID();

    private static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(true, data, "ok", null, null);
    }

    private MaterialResourceResponse resource(String status) {
        return new MaterialResourceResponse(resourceId, null, org, null, "LT-1", "Toyota Hilux", "VEHICLE", "SN-1", status);
    }

    private VehicleRequest request(String plate, String serial) {
        VehicleRequest r = mock(VehicleRequest.class);
        when(r.licensePlate()).thenReturn(plate);
        when(r.vehicleSerialNumber()).thenReturn(serial);
        return r;
    }

    @Test
    void createRemoteVehicle_createsAgencyOnceAndRegistersResource() {
        UUID agency = UUID.randomUUID();
        when(organizations.listAgencies(anyString(), anyString(), anyString(), eq(org))).thenReturn(Mono.just(ok(List.of())));
        when(organizations.createAgency(anyString(), anyString(), anyString(), eq(org), any()))
                .thenReturn(Mono.just(ok(new KernelOrganizationApiClient.AgencyResponse(agency, org, "FLEET-DEPOT", "Depot", "ACTIVE"))));
        when(resources.registerResource(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(ok(resource("IN_USE"))));

        StepVerifier.create(adapter.createRemoteVehicle(request("lt 1-ab", " "), "user-token", "Toyota", "Hilux",
                        null, null, null, VehicleRemoteContext.empty()))
                .assertNext(v -> {
                    assertEquals(resourceId, v.kernelResourceId());
                    assertEquals("ON_TRIP", v.status());
                })
                .verifyComplete();

        ArgumentCaptor<KernelResourceApiClient.RegisterMaterialResourceRequest> body =
                ArgumentCaptor.forClass(KernelResourceApiClient.RegisterMaterialResourceRequest.class);
        verify(resources).registerResource(eq("Bearer user-token"), eq("tenant"), eq(org.toString()), body.capture());
        assertEquals("LT-1-AB", body.getValue().resourceCode());
        assertEquals("lt 1-ab", body.getValue().serialNumber());
        assertEquals(agency, body.getValue().agencyId());
        assertEquals("Toyota Hilux", body.getValue().name());

        // Second creation reuses the cached agency.
        StepVerifier.create(adapter.createRemoteVehicle(request("LT2", "VIN2"), "Bearer t", "A", "B",
                null, null, null, VehicleRemoteContext.empty())).expectNextCount(1).verifyComplete();
        verify(organizations, times(1)).listAgencies(anyString(), anyString(), anyString(), any());
    }

    @Test
    void createRemoteVehicle_usesContextOrganizationAndExistingAgency_andFallsBackToSystemToken() {
        UUID ctxOrg = UUID.randomUUID();
        UUID agency = UUID.randomUUID();
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("system"));
        when(organizations.listAgencies(anyString(), anyString(), anyString(), eq(ctxOrg))).thenReturn(Mono.just(ok(
                List.of(new KernelOrganizationApiClient.AgencyResponse(agency, ctxOrg, "A", "A", "ACTIVE")))));
        when(resources.registerResource(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(ok(resource("MAINTENANCE"))));

        StepVerifier.create(adapter.createRemoteVehicle(request("LT3", "VIN3"), null, "A", "B", null, null, null,
                        new VehicleRemoteContext(ctxOrg, null)))
                .assertNext(v -> assertEquals("MAINTENANCE", v.status()))
                .verifyComplete();
        verify(resources).registerResource(eq("Bearer system"), eq("tenant"), eq(ctxOrg.toString()), any());
        verify(organizations, never()).createAgency(any(), any(), any(), any(), any());
    }

    @Test
    void createRemoteVehicle_kernelFailures_degradeToEmpty() {
        when(organizations.listAgencies(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(ok(List.of())));
        when(organizations.createAgency(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(Mono.just(new ApiResponse<>(false, null, "denied", null, null)));
        StepVerifier.create(adapter.createRemoteVehicle(request("LT4", null), "t", "A", "B", null, null, null,
                VehicleRemoteContext.empty())).verifyComplete();

        when(organizations.listAgencies(anyString(), anyString(), anyString(), any())).thenReturn(Mono.error(
                WebClientResponseException.create(500, "x", new HttpHeaders(), new byte[0], null)));
        StepVerifier.create(adapter.createRemoteVehicle(request("LT4", null), "t", "A", "B", null, null, null,
                VehicleRemoteContext.empty())).verifyComplete();
    }

    @Test
    void getExternalVehicleInfo_prefersLocalFieldsOverRemote() {
        VehicleLocalEntity local = new VehicleLocalEntity();
        local.setId(vehicleId);
        local.setKernelResourceId(resourceId);
        local.setBrand("Local brand");
        local.setTankCapacity(new BigDecimal("60"));
        when(vehicles.findById(vehicleId)).thenReturn(Mono.just(local));
        when(resources.getResource(anyString(), anyString(), anyString(), eq(resourceId))).thenReturn(Mono.just(ok(resource(null))));

        StepVerifier.create(adapter.getExternalVehicleInfo(vehicleId, "t"))
                .assertNext(v -> {
                    assertEquals(vehicleId, v.id());
                    assertEquals("Local brand", v.brand());
                    assertEquals("Toyota Hilux", v.model());
                    assertEquals("SN-1", v.licensePlate());
                    assertEquals(60.0, v.tankCapacity());
                    assertEquals("AVAILABLE", v.status());
                })
                .verifyComplete();
        StepVerifier.create(adapter.updateRemoteVehicle(vehicleId, null, "t", null, null, null, null, null, null))
                .expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.patchRemoteVehicle(vehicleId, Map.of(), "t")).expectNextCount(1).verifyComplete();
    }

    @Test
    void getExternalVehicleInfo_errorsAreSwallowed() {
        VehicleLocalEntity local = new VehicleLocalEntity();
        local.setId(vehicleId);
        when(vehicles.findById(vehicleId)).thenReturn(Mono.just(local));
        when(resources.getResource(anyString(), anyString(), anyString(), eq(vehicleId)))
                .thenReturn(Mono.just(new ApiResponse<>(false, null, "missing", null, null)));
        StepVerifier.create(adapter.getExternalVehicleInfo(vehicleId, "t")).verifyComplete();
    }

    @Test
    void deleteRemoteVehicle_unassignsResource() {
        VehicleLocalEntity local = new VehicleLocalEntity();
        local.setId(vehicleId);
        when(vehicles.findById(vehicleId)).thenReturn(Mono.just(local));
        when(resources.unassignResource(anyString(), anyString(), anyString(), eq(vehicleId))).thenReturn(Mono.just(ok(resource("AVAILABLE"))));
        StepVerifier.create(adapter.deleteRemoteVehicle(vehicleId, "t")).verifyComplete();
        verify(resources).unassignResource("Bearer t", "tenant", org.toString(), vehicleId);

        when(resources.unassignResource(anyString(), anyString(), anyString(), any())).thenReturn(Mono.error(new IllegalStateException()));
        StepVerifier.create(adapter.deleteRemoteVehicle(vehicleId, "t")).verifyComplete();
    }

    @Test
    void assignDriverRemote_resolvesAssigneeFromActorThenKernelIdThenLocalId() {
        UUID driverId = UUID.randomUUID();
        VehicleLocalEntity local = new VehicleLocalEntity();
        local.setId(vehicleId);
        local.setKernelResourceId(resourceId);
        when(vehicles.findById(vehicleId)).thenReturn(Mono.just(local));
        when(resources.assignResource(anyString(), anyString(), anyString(), any(), any())).thenReturn(Mono.just(ok(resource("IN_USE"))));
        ArgumentCaptor<KernelResourceApiClient.AssignMaterialResourceRequest> body =
                ArgumentCaptor.forClass(KernelResourceApiClient.AssignMaterialResourceRequest.class);

        UUID actor = UUID.randomUUID();
        DriverEntity d = new DriverEntity();
        d.setKernelActorId(actor);
        when(drivers.findById(driverId)).thenReturn(Mono.just(d));
        StepVerifier.create(adapter.assignDriverRemote(vehicleId, driverId, "t")).verifyComplete();

        UUID kernelUser = UUID.randomUUID();
        when(drivers.findById(driverId)).thenReturn(Mono.just(new DriverEntity()));
        when(users.findById(driverId)).thenReturn(Mono.just(UserLocalEntity.builder().id(driverId).kernelId(kernelUser).build()));
        StepVerifier.create(adapter.assignDriverRemote(vehicleId, driverId, "t")).verifyComplete();

        when(users.findById(driverId)).thenReturn(Mono.empty());
        StepVerifier.create(adapter.assignDriverRemote(vehicleId, driverId, "t")).verifyComplete();

        verify(resources, times(3)).assignResource(eq("Bearer t"), eq("tenant"), eq(org.toString()), eq(resourceId), body.capture());
        assertEquals(List.of(actor, kernelUser, driverId), body.getAllValues().stream().map(b -> b.assigneeId()).toList());
        assertTrue(body.getAllValues().stream().allMatch(b -> "ACTOR".equals(b.assigneeType())));

        when(resources.assignResource(anyString(), anyString(), anyString(), any(), any())).thenReturn(Mono.error(new IllegalStateException()));
        StepVerifier.create(adapter.assignDriverRemote(vehicleId, driverId, "t")).verifyComplete();
    }

    @Test
    void unsupportedOperations_areNoOps() {
        assertTrue(adapter.isKernelMode());
        StepVerifier.create(adapter.uploadDocument(vehicleId, "X", null, "t")).verifyComplete();
        StepVerifier.create(adapter.deleteDocument(vehicleId, "X", "t")).verifyComplete();
        StepVerifier.create(adapter.addImage(vehicleId, null, "t")).verifyComplete();
        StepVerifier.create(adapter.getImages(vehicleId, "t")).verifyComplete();
        StepVerifier.create(adapter.deleteImage("i", "t")).verifyComplete();
        StepVerifier.create(adapter.getReferenceData("brands", "t")).verifyComplete();
    }
}
