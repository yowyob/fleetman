package com.yowyob.fleet.domain.ports.out;

import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Port sortant vers organization-core du Kernel.
 * <p>
 * Modèle Yowyob One ID (088) : une entreprise FleetMan = une organisation Kernel, créée par
 * l'entreprise elle-même sur la plateforme ; une flotte = une agence de cette organisation, créée
 * par FleetMan. FleetMan ne crée plus d'organisation (l'ancien « une flotte = une organisation »
 * et ses appels create / approve / subscribe ont été retirés).
 */
public interface ExternalOrganizationPort {

    boolean isEnabled();

    Mono<OrganizationInfo> getOrganization(UUID organizationId, String bearerToken);

    /** {@code POST /api/organizations/{organizationId}/agencies}. */
    Mono<AgencyInfo> createAgency(UUID organizationId, CreateAgencyCommand command, String bearerToken);

    /** {@code POST /api/organizations/{organizationId}/agencies/{agencyId}/close}. */
    Mono<Void> closeAgency(UUID organizationId, UUID agencyId, String reason, String bearerToken);

    record OrganizationInfo(
            UUID id,
            UUID tenantId,
            String displayName,
            String governanceStatus,
            boolean active
    ) {}

    record AgencyInfo(UUID id, UUID organizationId, String code, String name, String governanceStatus) {}

    record CreateAgencyCommand(String code, String name, String description, String city, String phone) {}
}
