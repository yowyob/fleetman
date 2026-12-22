package com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;
import java.util.UUID;

@Table(name = "fleets", schema = "fleet")
@Data @NoArgsConstructor @AllArgsConstructor
public class FleetEntity implements Persistable<UUID> {
    @Id
    private UUID id;

    @Override
    public UUID getId() { return this.id; }

    @Column("manager_id")
    private UUID managerId;

    /** Entreprise propriétaire (= administrateur, fleet.companies.id). */
    @Column("company_id")
    private UUID companyId;

    private String name;

    @Column("phone_number")
    private String phoneNumber;

    @Column("monthly_budget")
    private java.math.BigDecimal monthlyBudget;

    @Column("kernel_organization_id")
    private UUID kernelOrganizationId;

    /** Agence Kernel de la flotte (088). */
    @Column("kernel_agency_id")
    private UUID kernelAgencyId;

    @Column("tenant_id")
    private UUID tenantId;

    @Column("created_at")
    private Instant createdAt;

    @Column("updated_at")
    private Instant updatedAt;

    @Column("deleted_at")
    private Instant deletedAt;

    @Column("created_by")
    private UUID createdBy;

    // --- R2DBC Persistable Logic ---

    @Transient // Ce champ n'est pas mappé en base
    private boolean isNew = false;

    @Override
    public boolean isNew() {
        // Si isNew est true OU si l'id est null, on considère que c'est une création
        return isNew || id == null;
    }
}
