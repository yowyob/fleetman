package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import tools.jackson.databind.ObjectMapper;
import com.yowyob.fleet.domain.ports.out.ExternalOrganizationPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.ApiResponse;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelOrganizationApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.kernel.exception.KernelException;
import com.yowyob.fleet.infrastructure.config.KernelTokenHolder;
import com.yowyob.fleet.infrastructure.support.PassThroughCircuitBreaker;
import com.yowyob.fleet.infrastructure.support.StubExchange;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KernelKycAndOrganizationAdapterTest {

    // ── KYC ───────────────────────────────────────────────────────────────

    private final KernelTokenHolder tokens = mock(KernelTokenHolder.class);

    private KernelKycAdapter kyc(StubExchange http) {
        return new KernelKycAdapter(http.webClient(), tokens, PassThroughCircuitBreaker.kernelCallSupport(),
                new ObjectMapper(), "tenant-1");
    }

    @Test
    void kycVerify_mapsWrappedAnalysis() {
        StubExchange http = new StubExchange().on("POST /api/kyc/verify", HttpStatus.OK, """
                {"data":{"documentType":"PERMIT","documentNumber":"B-123","holderName":" ","isValid":true,
                 "confidenceScore":0.93,"hasUncertainty":false,"additionalFields":{"category":"B","points":12},
                 "expirationDate":null}}
                """);
        StepVerifier.create(kyc(http).verify(new byte[]{1}, "permit.jpg", "image/jpeg", "user"))
                .assertNext(a -> {
                    assertEquals("PERMIT", a.documentType());
                    assertEquals("B-123", a.documentNumber());
                    assertNull(a.holderName());
                    assertNull(a.expirationDate());
                    assertTrue(a.isValid());
                    assertEquals(0.93, a.confidenceScore());
                    assertFalse(a.hasUncertainty());
                    assertEquals(Map.of("category", "B", "points", "12"), a.additionalFields());
                })
                .verifyComplete();
        assertEquals("Bearer user", http.last().headers().getFirst("Authorization"));
        assertEquals("tenant-1", http.last().headers().getFirst("X-Tenant-Id"));
    }

    @Test
    void kycVerify_flatPayloadAndSystemToken() {
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("Bearer system"));
        StubExchange http = new StubExchange().on("POST /api/kyc/verify", HttpStatus.OK, "{\"isValid\":false,\"validationMessage\":\"blurry\"}");
        StepVerifier.create(kyc(http).verify(new byte[]{1}, null, null, null))
                .assertNext(a -> {
                    assertFalse(a.isValid());
                    assertEquals("blurry", a.validationMessage());
                    assertNull(a.confidenceScore());
                    assertEquals(Map.of(), a.additionalFields());
                })
                .verifyComplete();
        assertEquals("Bearer system", http.last().headers().getFirst("Authorization"));
    }

    @Test
    void kycFailures_degradeToKycUnavailable() {
        StubExchange broken = new StubExchange().on("POST /api/kyc/verify", HttpStatus.OK, "not-json");
        StepVerifier.create(kyc(broken).verify(new byte[]{1}, "a.pdf", "application/pdf", "t"))
                .expectErrorSatisfies(e -> assertEquals("KYC_UNAVAILABLE", ((KernelException) e).getKernelCode())).verify();
        StubExchange down = new StubExchange().on("POST /api/kyc/verify", HttpStatus.BAD_GATEWAY, "{}");
        StepVerifier.create(kyc(down).verify(new byte[]{1}, "a.pdf", "application/pdf", "t"))
                .expectError(KernelException.class).verify();
    }

    // ── Organizations ─────────────────────────────────────────────────────

    private final KernelOrganizationApiClient orgs = mock(KernelOrganizationApiClient.class);
    private final KernelOrganizationAdapter orgAdapter =
            new KernelOrganizationAdapter(orgs, PassThroughCircuitBreaker.kernelCallSupport(), "tenant-1");
    private final UUID orgId = UUID.randomUUID();

    private static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(true, data, "ok", null, null);
    }

    private static <T> ApiResponse<T> ko(String message) {
        return new ApiResponse<>(false, null, message, null, null);
    }

    private KernelOrganizationApiClient.OrganizationResponse org(String display) {
        return new KernelOrganizationApiClient.OrganizationResponse(orgId, null, null, "APPROVED", "ACME", display,
                "Acme SARL", "ACTIVE", true);
    }

    @Test
    void getAndCreateOrganization_mapDisplayNameWithLegalFallback() {
        when(orgs.getOrganization("Bearer t", "tenant-1", orgId.toString(), orgId)).thenReturn(Mono.just(ok(org(null))));
        StepVerifier.create(orgAdapter.getOrganization(orgId, "t"))
                .assertNext(o -> {
                    assertEquals("Acme SARL", o.displayName());
                    assertTrue(o.active());
                })
                .verifyComplete();

        assertTrue(orgAdapter.isEnabled());
    }

    @Test
    void invalidOrganizationResponses_degradeToEmpty() {
        when(orgs.getOrganization(anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(ko("nope")));
        StepVerifier.create(orgAdapter.getOrganization(orgId, "t")).verifyComplete();
    }

    @Test
    void createAgency_mapsKernelAgencyAndFailsOnRefusal() {
        UUID agencyId = UUID.randomUUID();
        when(orgs.createAgency(eq("Bearer t"), eq("tenant-1"), eq(orgId.toString()), eq(orgId), any()))
                .thenReturn(Mono.just(ok(new KernelOrganizationApiClient.AgencyResponse(agencyId, null, "FM-N", "North", "ACTIVE"))));
        StepVerifier.create(orgAdapter.createAgency(orgId,
                        new ExternalOrganizationPort.CreateAgencyCommand("FM-N", "North", "Flotte", null, null), "t"))
                .assertNext(a -> {
                    assertEquals(agencyId, a.id());
                    assertEquals(orgId, a.organizationId());
                })
                .verifyComplete();
        verify(orgs).createAgency(eq("Bearer t"), eq("tenant-1"), eq(orgId.toString()), eq(orgId),
                org.mockito.ArgumentMatchers.argThat(r -> "FM-N".equals(r.code()) && "North".equals(r.name())));
        when(orgs.createAgency(anyString(), anyString(), anyString(), eq(orgId), any())).thenReturn(Mono.just(ko("refused")));
        StepVerifier.create(orgAdapter.createAgency(orgId,
                        new ExternalOrganizationPort.CreateAgencyCommand("FM-N", "North", null, null, null), "t"))
                .expectError(IllegalStateException.class).verify();
    }

    @Test
    void closeAgency_failsOnKernelRefusal() {
        UUID agencyId = UUID.randomUUID();
        when(orgs.closeAgency(anyString(), anyString(), anyString(), eq(orgId), eq(agencyId), any())).thenReturn(Mono.just(ok(null)));
        StepVerifier.create(orgAdapter.closeAgency(orgId, agencyId, "x", "t")).verifyComplete();
        when(orgs.closeAgency(anyString(), anyString(), anyString(), eq(orgId), eq(agencyId), any())).thenReturn(Mono.just(ko("no")));
        StepVerifier.create(orgAdapter.closeAgency(orgId, agencyId, "x", "t")).expectError(IllegalStateException.class).verify();
    }

    @Test
    void inviteEmployee_returnsTheOneIdUserAndPropagatesRefusals() {
        var adapter = new KernelMembershipAdapter(orgs, PassThroughCircuitBreaker.kernelCallSupport(), "tenant-1");
        UUID user = UUID.randomUUID();
        UUID agency = UUID.randomUUID();
        when(orgs.inviteEmployee(eq("Bearer t"), eq("tenant-1"), eq(orgId.toString()), eq(orgId), any()))
                .thenReturn(Mono.just(ok(new KernelOrganizationApiClient.EmployeeMembershipResponse(UUID.randomUUID(), orgId,
                        user, null, "j@x.cm", agency, "North", null, null, "ACTIVE"))));
        var cmd = new com.yowyob.fleet.domain.ports.out.ExternalMembershipPort.InviteCommand("j@x.cm", "J", "D", null, agency, "Gestionnaire");
        StepVerifier.create(adapter.inviteEmployee(orgId, cmd, "t"))
                .assertNext(m -> {
                    assertEquals(user, m.userId());
                    assertEquals(agency, m.agencyId());
                })
                .verifyComplete();
        verify(orgs).inviteEmployee(eq("Bearer t"), eq("tenant-1"), eq(orgId.toString()), eq(orgId),
                org.mockito.ArgumentMatchers.argThat(r -> "j@x.cm".equals(r.email()) && agency.equals(r.agencyId())));
        when(orgs.inviteEmployee(anyString(), anyString(), anyString(), eq(orgId), any())).thenReturn(Mono.just(ko("no")));
        StepVerifier.create(adapter.inviteEmployee(orgId, cmd, "t")).expectError(IllegalStateException.class).verify();
        assertTrue(adapter.isEnabled());
        assertFalse(new NoOpMembershipAdapter().isEnabled());
    }
}
