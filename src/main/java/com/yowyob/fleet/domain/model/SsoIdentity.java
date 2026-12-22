package com.yowyob.fleet.domain.model;

import java.util.UUID;

/**
 * Identité Yowyob One ID de l'appelant, lue dans son jeton (déjà vérifié par la sécurité).
 *
 * @param principalId    id vu par FleetMan (id local après rapprochement, sinon {@code sub})
 * @param kernelUserId   {@code sub} du jeton (identité Yowyob)
 * @param organizationId organisation du contexte de travail ({@code organizationId} / {@code oid})
 * @param agencyId       agence du contexte ({@code agencyId} / {@code aid}), souvent nulle
 * @param bearerToken    jeton de l'appelant, pour appeler le Kernel en son nom
 */
public record SsoIdentity(
        UUID principalId,
        UUID kernelUserId,
        String email,
        String username,
        UUID tenantId,
        UUID organizationId,
        UUID agencyId,
        String bearerToken
) {}
