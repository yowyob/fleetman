package com.yowyob.fleet.infrastructure.adapters.outbound.external.client;

import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient.ApiResponse;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.UUID;

/** Client organization-core Kernel. */
@HttpExchange
public interface KernelOrganizationApiClient {

    @GetExchange("/api/organizations/{organizationId}")
    Mono<ApiResponse<OrganizationResponse>> getOrganization(
            @RequestHeader("Authorization") String bearerToken,
            @RequestHeader("X-Tenant-Id") String tenantId,
            @RequestHeader("X-Organization-Id") String organizationIdHeader,
            @PathVariable("organizationId") UUID organizationId);

    record OrganizationResponse(
            UUID id,
            UUID tenantId,
            UUID businessActorId,
            String governanceStatus,
            String code,
            String displayName,
            String legalName,
            String status,
            boolean isActive
    ) {}

    @GetExchange("/api/organizations/{organizationId}/agencies")
    Mono<KernelAuthApiClient.ApiResponse<List<AgencyResponse>>> listAgencies(
            @RequestHeader("Authorization") String bearerToken,
            @RequestHeader("X-Tenant-Id") String tenantId,
            @RequestHeader("X-Organization-Id") String organizationIdHeader,
            @PathVariable("organizationId") UUID organizationId);

    @PostExchange("/api/organizations/{organizationId}/agencies")
    Mono<KernelAuthApiClient.ApiResponse<AgencyResponse>> createAgency(
            @RequestHeader("Authorization") String bearerToken,
            @RequestHeader("X-Tenant-Id") String tenantId,
            @RequestHeader("X-Organization-Id") String organizationIdHeader,
            @PathVariable("organizationId") UUID organizationId,
            @RequestBody CreateAgencyRequest request);

    @PostExchange("/api/organizations/{organizationId}/agencies/{agencyId}/close")
    Mono<KernelAuthApiClient.ApiResponse<AgencyResponse>> closeAgency(
            @RequestHeader("Authorization") String bearerToken,
            @RequestHeader("X-Tenant-Id") String tenantId,
            @RequestHeader("X-Organization-Id") String organizationIdHeader,
            @PathVariable("organizationId") UUID organizationId,
            @PathVariable("agencyId") UUID agencyId,
            @RequestBody GovernanceActionRequest request);

    /**
     * Fiche d'employé d'une personne dans l'organisation, avec son agence (swagger Kernel :
     * InviteEmployeeRequest, seul {@code email} est obligatoire ; sans mot de passe, la personne
     * garde son compte Yowyob One ID).
     */
    @PostExchange("/api/employees/invite")
    Mono<KernelAuthApiClient.ApiResponse<EmployeeMembershipResponse>> inviteEmployee(
            @RequestHeader("Authorization") String bearerToken,
            @RequestHeader("X-Tenant-Id") String tenantId,
            @RequestHeader("X-Organization-Id") String organizationIdHeader,
            @RequestParam("organizationId") UUID organizationId,
            @RequestBody InviteEmployeeRequest request);

    record GovernanceActionRequest(String reason) {}

    record AgencyResponse(UUID id, UUID organizationId, String code, String name, String governanceStatus) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record CreateAgencyRequest(String code, String name, String shortName, String longName, String description,
                               String city, String phone, Boolean active, Boolean isHeadquarter) {
        /** Agence minimale (code et nom). */
        public CreateAgencyRequest(String code, String name) {
            this(code, name, null, null, null, null, null, null, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record InviteEmployeeRequest(String email, String firstName, String lastName, String phoneNumber,
                                 UUID agencyId, String jobTitle) {}

    record EmployeeMembershipResponse(UUID id, UUID organizationId, UUID userId, UUID actorId, String email,
                                      UUID agencyId, String agencyName, UUID roleId, String roleName, String status) {}
}
