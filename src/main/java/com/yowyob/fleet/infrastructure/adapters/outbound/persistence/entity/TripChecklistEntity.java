package com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity;

import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** Check-list avant départ d'un trajet (une par trajet, la dernière remplace la précédente). */
@Table(name = "trip_checklists", schema = "fleet")
@Data
@NoArgsConstructor
public class TripChecklistEntity implements Persistable<UUID> {
    @Id
    private UUID id;
    @Column("trip_id")
    private UUID tripId;
    @Column("vehicle_id")
    private UUID vehicleId;
    /** Remorque contrôlée avec le véhicule (085), nulle sans remorque. */
    @Column("trailer_id")
    private UUID trailerId;
    @Column("filled_by")
    private UUID filledBy;
    @Column("filled_by_role")
    private String filledByRole;
    @Column("filled_at")
    private LocalDateTime filledAt;
    private String result;
    private String decision;
    @Column("decided_by")
    private UUID decidedBy;
    @Column("decided_at")
    private LocalDateTime decidedAt;
    @Column("decision_reason")
    private String decisionReason;
    @Column("created_at")
    private LocalDateTime createdAt;
    @Column("updated_at")
    private LocalDateTime updatedAt;
    @Column("tenant_id")
    private UUID tenantId;

    @Transient
    private boolean isNew = false;

    @Override
    public boolean isNew() {
        return isNew;
    }
}
