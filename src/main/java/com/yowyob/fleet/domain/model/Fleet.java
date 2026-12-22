package com.yowyob.fleet.domain.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Flotte. {@code kernelOrganizationId} : organisation Kernel de l'entreprise qui contient l'agence
 * de la flotte (avant 088 : ancienne organisation propre à la flotte). {@code kernelAgencyId} :
 * agence Kernel de la flotte (Yowyob One ID), nulle tant qu'elle n'a pas été créée.
 */
public record Fleet(
    UUID id,
    UUID managerId,
    String name,
    String phoneNumber,
    BigDecimal monthlyBudget,
    Instant createdAt,
    Integer vehicleCount,
    UUID kernelOrganizationId,
    UUID kernelAgencyId
) {
    /** Constructeur canonique, celui que MapStruct utilise. */
    @Default
    public Fleet {
    }

    /** Sans agence Kernel (code et tests antérieurs à 088). */
    public Fleet(UUID id, UUID managerId, String name, String phoneNumber, BigDecimal monthlyBudget, Instant createdAt,
                 Integer vehicleCount, UUID kernelOrganizationId) {
        this(id, managerId, name, phoneNumber, monthlyBudget, createdAt, vehicleCount, kernelOrganizationId, null);
    }
}
