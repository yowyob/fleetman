package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAdminApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.ApiResponse;
import com.yowyob.fleet.infrastructure.config.KernelRoleRegistry;
import com.yowyob.fleet.infrastructure.config.KernelTokenHolder;
import com.yowyob.fleet.infrastructure.support.PassThroughCircuitBreaker;
import com.yowyob.fleet.infrastructure.support.StubExchange;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDate;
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

class KernelActorAndDocumentHubAdapterTest {

    private final KernelTokenHolder tokens = mock(KernelTokenHolder.class);
    private final KernelAdminApiClient admin = mock(KernelAdminApiClient.class);
    private final UUID tenant = UUID.randomUUID();
    private final UUID org = UUID.randomUUID();
    private final UUID roleId = UUID.randomUUID();

    private static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(true, data, "ok", null, null);
    }

    // ── Role registry ─────────────────────────────────────────────────────

    @Test
    void roleRegistry_prefersValidOverridesThenKernelCatalogue() {
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("sys"));
        when(admin.listRoles("Bearer sys", tenant.toString(), org.toString())).thenReturn(Mono.just(ok(List.of(
                new KernelAdminApiClient.RoleDto(roleId, "FLEET_DRIVER", "Driver", "TENANT"),
                new KernelAdminApiClient.RoleDto(null, "BROKEN", "x", "TENANT")))));
        UUID overridden = UUID.randomUUID();
        KernelRoleRegistry registry = new KernelRoleRegistry(admin, tokens, tenant.toString(), org.toString(),
                Map.of("FLEET_ADMIN", overridden.toString(), "FLEET_DRIVER", "not-a-uuid"));

        StepVerifier.create(registry.resolve("FLEET_ADMIN")).expectNext(overridden).verifyComplete();
        StepVerifier.create(registry.resolve("FLEET_DRIVER")).expectNext(roleId).verifyComplete();
        StepVerifier.create(registry.resolve("UNKNOWN")).verifyComplete();
        StepVerifier.create(registry.resolve(" ")).verifyComplete();
        // The catalogue is cached.
        verify(admin, times(1)).listRoles(anyString(), anyString(), anyString());
    }

    @Test
    void roleRegistry_failuresYieldNoRole() {
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("sys"));
        when(admin.listRoles(anyString(), anyString(), anyString())).thenReturn(Mono.just(new ApiResponse<>(false, null, "no", null, null)));
        StepVerifier.create(new KernelRoleRegistry(admin, tokens, "t", "o", Map.of()).resolve("FLEET_DRIVER")).verifyComplete();
        when(admin.listRoles(anyString(), anyString(), anyString())).thenReturn(Mono.error(new IllegalStateException()));
        StepVerifier.create(new KernelRoleRegistry(admin, tokens, "t", "o", Map.of()).resolve("FLEET_DRIVER")).verifyComplete();
    }

    @Test
    void roleRegistry_doesNotCacheAFailedLookup() {
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("sys"));
        when(admin.listRoles(anyString(), anyString(), anyString()))
                .thenReturn(Mono.error(new IllegalStateException("kernel unreachable")))
                .thenReturn(Mono.just(ok(List.of(new KernelAdminApiClient.RoleDto(roleId, "FLEET_DRIVER", "Driver", "TENANT")))));
        KernelRoleRegistry registry = new KernelRoleRegistry(admin, tokens, "t", "o", Map.of());

        // Kernel unreachable (typically at startup): no role this time...
        StepVerifier.create(registry.resolve("FLEET_DRIVER")).verifyComplete();
        // ...but the next account creation asks again instead of reusing the empty answer for 30 minutes.
        StepVerifier.create(registry.resolve("FLEET_DRIVER")).expectNext(roleId).verifyComplete();
        StepVerifier.create(registry.resolve("FLEET_DRIVER")).expectNext(roleId).verifyComplete();
        verify(admin, times(2)).listRoles(anyString(), anyString(), anyString());
    }

    // ── Actor provisioning ────────────────────────────────────────────────

    private KernelActorAdapter actorAdapter() {
        KernelRoleRegistry registry = mock(KernelRoleRegistry.class);
        when(registry.resolve("FLEET_DRIVER")).thenReturn(Mono.just(roleId));
        when(registry.resolve("FLEET_MANAGER")).thenReturn(Mono.empty());
        return new KernelActorAdapter(admin, tokens, PassThroughCircuitBreaker.kernelCallSupport(), registry,
                tenant.toString(), org.toString());
    }

    @Test
    void provisionDriver_createsActorLinksItAndAssignsRole() {
        UUID actorId = UUID.randomUUID();
        UUID user = UUID.randomUUID();
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("sys"));
        when(admin.createActor(eq("Bearer sys"), eq(tenant.toString()), eq(org.toString()), any()))
                .thenReturn(Mono.just(ok(new KernelAdminApiClient.ActorResponse(actorId, org, "d@x", "DRIVER"))));
        when(admin.linkOrganizationActor(anyString(), anyString(), anyString(), eq(org), any())).thenReturn(Mono.just(ok(null)));
        when(admin.assignRole(anyString(), anyString(), anyString(), eq(user), any())).thenReturn(Mono.just(ok(null)));

        KernelActorAdapter adapter = actorAdapter();
        StepVerifier.create(adapter.provisionDriverActor(user, "d@x", null, "Doe", org, "FLEET_DRIVER"))
                .expectNext(actorId).verifyComplete();

        ArgumentCaptor<KernelAdminApiClient.CreateActorRequest> created = ArgumentCaptor.forClass(KernelAdminApiClient.CreateActorRequest.class);
        verify(admin).createActor(anyString(), anyString(), anyString(), created.capture());
        assertEquals("", created.getValue().firstName());
        ArgumentCaptor<KernelAdminApiClient.AssignRoleRequest> role = ArgumentCaptor.forClass(KernelAdminApiClient.AssignRoleRequest.class);
        verify(admin).assignRole(eq("Bearer sys"), eq(tenant.toString()), eq(org.toString()), eq(user), role.capture());
        assertEquals(roleId, role.getValue().roleId());
        assertEquals(tenant, role.getValue().scopeId());
        assertTrue(adapter.isEnabled());
    }

    @Test
    void provisionActor_skipsWithoutOrganizationAndSwallowsKernelFailures() {
        KernelActorAdapter adapter = actorAdapter();
        StepVerifier.create(adapter.provisionDriverActor(UUID.randomUUID(), "x", "a", "b", null, "FLEET_DRIVER")).verifyComplete();

        when(tokens.getValidAccessToken()).thenReturn(Mono.just("sys"));
        when(admin.createActor(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(new ApiResponse<>(false, null, null, null, null)));
        StepVerifier.create(adapter.provisionDriverActor(UUID.randomUUID(), "x", "a", "b", org, "FLEET_MANAGER")).verifyComplete();
        when(admin.createActor(anyString(), anyString(), anyString(), any())).thenReturn(Mono.error(new IllegalStateException("down")));
        StepVerifier.create(adapter.provisionDriverActor(UUID.randomUUID(), "x", "a", "b", org, "FLEET_MANAGER")).verifyComplete();
        verify(admin, never()).linkOrganizationActor(any(), any(), any(), any(), any());
    }

    @Test
    void assignPlatformRole_ignoresMissingInputsAndUnknownRoles() {
        KernelActorAdapter adapter = actorAdapter();
        StepVerifier.create(adapter.assignPlatformRole(null, "FLEET_DRIVER")).verifyComplete();
        StepVerifier.create(adapter.assignPlatformRole(UUID.randomUUID(), null)).verifyComplete();
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("Bearer sys"));
        StepVerifier.create(adapter.assignPlatformRole(UUID.randomUUID(), "FLEET_MANAGER")).verifyComplete();
        verify(admin, never()).assignRole(any(), any(), any(), any(), any());
        when(admin.assignRole(anyString(), anyString(), anyString(), any(), any())).thenReturn(Mono.error(new IllegalStateException()));
        StepVerifier.create(adapter.assignPlatformRole(UUID.randomUUID(), "FLEET_DRIVER")).verifyComplete();
    }

    // ── Document hub ──────────────────────────────────────────────────────

    @Test
    void documentHub_attachReviewAndPolicyCallsCarryTenantHeaders() {
        UUID linkId = UUID.randomUUID();
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("Bearer sys"));
        StubExchange http = new StubExchange()
                .on("POST /api/document-hub/links", HttpStatus.OK, "{\"data\":{\"id\":\"" + linkId + "\"}}")
                .on("POST /api/document-governance/documents/", HttpStatus.OK, "{}")
                .on("PUT /api/document-governance/organizations/", HttpStatus.OK, "{}");
        KernelDocumentHubAdapter hub = new KernelDocumentHubAdapter(http.webClient(), tokens, "tenant-1", org);

        StepVerifier.create(hub.attach("VEHICLE", UUID.randomUUID(), UUID.randomUUID(), "INSURANCE", "Policy"))
                .expectNext(linkId).verifyComplete();
        assertEquals("Bearer sys", http.last().headers().getFirst("Authorization"));
        assertEquals(org.toString(), http.last().headers().getFirst("X-Organization-Id"));
        StepVerifier.create(hub.review(linkId, "APPROVED", LocalDate.of(2027, 1, 1), "ok")).verifyComplete();
        assertTrue(http.last().url().getPath().endsWith("/documents/" + linkId + "/reviews"));
        StepVerifier.create(hub.upsertPolicy("VEHICLE", "INSURANCE", true)).verifyComplete();
        assertTrue(http.last().url().getPath().endsWith("/policies/VEHICLE/INSURANCE"));

        StepVerifier.create(hub.attach("VEHICLE", UUID.randomUUID(), null, "X", "Y")).verifyComplete();
        StepVerifier.create(hub.review(null, "APPROVED", null, null)).verifyComplete();
    }

    @Test
    void documentHub_kernelErrorsAreSwallowed() {
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("sys"));
        StubExchange failing = new StubExchange();  // every call answers 404
        KernelDocumentHubAdapter hub = new KernelDocumentHubAdapter(failing.webClient(), tokens, "tenant-1", org);
        StepVerifier.create(hub.attach("VEHICLE", UUID.randomUUID(), UUID.randomUUID(), "X", "Y")).verifyComplete();
        StepVerifier.create(hub.review(UUID.randomUUID(), "REJECTED", null, "bad")).verifyComplete();
        StepVerifier.create(hub.upsertPolicy("DRIVER", "LICENSE", false)).verifyComplete();
        assertEquals(3, failing.requests.size());
    }
}
