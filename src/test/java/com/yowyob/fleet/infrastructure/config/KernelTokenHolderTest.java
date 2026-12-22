package com.yowyob.fleet.infrastructure.config;

import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.ApiResponse;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.DiscoverContextsResponse;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.DiscoveredContext;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.OrganizationRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KernelTokenHolderTest {

    private final KernelAuthApiClient client = mock(KernelAuthApiClient.class);
    private final KernelTokenHolder holder = new KernelTokenHolder(client);
    private final UUID configuredOrg = UUID.randomUUID();
    private final UUID fleetOrg = UUID.randomUUID();

    @BeforeEach
    void config() {
        ReflectionTestUtils.setField(holder, "username", "owner@x");
        ReflectionTestUtils.setField(holder, "password", "pw");
        ReflectionTestUtils.setField(holder, "defaultOrgId", "");
        ReflectionTestUtils.setField(holder, "serviceName", "FLEET_MANAGEMENT");
    }

    private static String jwt(long exp) {
        Base64.Encoder e = Base64.getUrlEncoder().withoutPadding();
        return "h." + e.encodeToString(("{\"exp\":" + exp + "}").getBytes(StandardCharsets.UTF_8)) + ".s";
    }

    private void stubLogin(List<DiscoveredContext> contexts, String token) {
        when(client.discoverContexts(any())).thenReturn(Mono.just(new ApiResponse<>(true,
                new DiscoverContextsResponse("sel", 60L, contexts), null, null, null)));
        var session = new KernelAuthApiClient.LoginResponse(UUID.randomUUID(), null, null, "owner", "owner@x", null,
                token, null, null, null, null, List.of(), null);
        when(client.selectContext(any())).thenReturn(Mono.just(new ApiResponse<>(true,
                new KernelAuthApiClient.ContextualLoginResponse(null, null, session), null, null, null)));
    }

    private KernelAuthApiClient.SelectContextRequest selected() {
        ArgumentCaptor<KernelAuthApiClient.SelectContextRequest> c = ArgumentCaptor.forClass(KernelAuthApiClient.SelectContextRequest.class);
        verify(client, org.mockito.Mockito.atLeastOnce()).selectContext(c.capture());
        return c.getValue();
    }

    @Test
    void validTokenIsCachedUntilExpiry() {
        long exp = Instant.now().plusSeconds(3600).getEpochSecond();
        stubLogin(List.of(new DiscoveredContext("ctx", null, null, null,
                List.of(new OrganizationRef(fleetOrg, "f", "FLEET_MANAGEMENT", null)))), jwt(exp));
        String first = holder.getValidAccessToken().block();
        String second = holder.getValidAccessToken().block();
        assertEquals(first, second);
        verify(client, times(1)).discoverContexts(any());
        assertEquals(Instant.ofEpochSecond(exp), holder.getCurrentTokenExpiry());
        assertEquals(fleetOrg, selected().organizationId());

        holder.forceRefresh().block();
        verify(client, times(2)).discoverContexts(any());
    }

    @Test
    void tokenCloseToExpiry_isRenewed() {
        stubLogin(List.of(new DiscoveredContext("ctx", null, null, null, null)), jwt(Instant.now().plusSeconds(30).getEpochSecond()));
        holder.getValidAccessToken().block();
        holder.getValidAccessToken().block();
        verify(client, times(2)).discoverContexts(any());
        assertNull(selected().organizationId());
    }

    @Test
    void configuredOrganization_winsOverServiceMatch() {
        ReflectionTestUtils.setField(holder, "defaultOrgId", configuredOrg.toString());
        stubLogin(List.of(
                new DiscoveredContext("fleet-ctx", null, null, null, List.of(new OrganizationRef(fleetOrg, "f", "FLEET_MANAGEMENT", null))),
                new DiscoveredContext("cfg-ctx", null, null, null, List.of(new OrganizationRef(configuredOrg, "c", "OTHER", null)))),
                "opaque-token");
        holder.getValidAccessToken().block();
        assertEquals("cfg-ctx", selected().contextId());
        assertEquals(configuredOrg, selected().organizationId());
        // Opaque token without exp: assume a 15 min lifetime.
        assertTrue(holder.getCurrentTokenExpiry().isAfter(Instant.now().plusSeconds(800)));
    }

    @Test
    void configuredOrgNotListed_isUsedForContextWithoutOrganizations_andInvalidOrgIsIgnored() {
        ReflectionTestUtils.setField(holder, "defaultOrgId", configuredOrg.toString());
        stubLogin(List.of(new DiscoveredContext("ctx", null, null, null, null)), jwt(Instant.now().plusSeconds(3600).getEpochSecond()));
        holder.getValidAccessToken().block();
        assertEquals(configuredOrg, selected().organizationId());

        KernelTokenHolder other = new KernelTokenHolder(client);
        ReflectionTestUtils.setField(other, "username", "owner@x");
        ReflectionTestUtils.setField(other, "password", "pw");
        ReflectionTestUtils.setField(other, "defaultOrgId", "not-a-uuid");
        ReflectionTestUtils.setField(other, "serviceName", "FLEET_MANAGEMENT");
        stubLogin(List.of(new DiscoveredContext("ctx2", null, null, null,
                List.of(new OrganizationRef(fleetOrg, "x", "OTHER", null)))), "a.!!!.c");
        other.getValidAccessToken().block();
        assertEquals(fleetOrg, selected().organizationId());
    }

    @Test
    void blankOwnerPassword_neverCallsTheKernel() {
        ReflectionTestUtils.setField(holder, "password", "  ");
        StepVerifier.create(holder.getValidAccessToken()).expectError(IllegalStateException.class).verify();
        org.mockito.Mockito.verify(client, org.mockito.Mockito.never()).discoverContexts(any());
    }

    @Test
    void failedDiscoveryOrSelection_propagatesError() {
        when(client.discoverContexts(any())).thenReturn(Mono.just(new ApiResponse<>(false, null, "bad", null, null)));
        StepVerifier.create(holder.getValidAccessToken()).expectError(IllegalStateException.class).verify();

        stubLogin(List.of(new DiscoveredContext("ctx", null, null, null, null)), "t");
        when(client.selectContext(any())).thenReturn(Mono.just(new ApiResponse<>(false, null, "bad", null, null)));
        StepVerifier.create(holder.getValidAccessToken()).expectError(IllegalStateException.class).verify();
        assertNull(holder.getCurrentTokenExpiry());
    }
}
