package com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity;

import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.domain.Persistable;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.util.UUID;

/** Réponse à un point de la check-list avant départ. */
@Table(name = "trip_checklist_items", schema = "fleet")
@Data
@NoArgsConstructor
public class TripChecklistItemEntity implements Persistable<UUID> {
    @Id
    private UUID id;
    @Column("checklist_id")
    private UUID checklistId;
    @Column("item_code")
    private String itemCode;
    private String status;
    private String severity;
    private String comment;
    @Column("photo_url")
    private String photoUrl;
    @Column("sort_order")
    private int sortOrder;

    @Transient
    private boolean isNew = false;

    @Override
    public boolean isNew() {
        return isNew;
    }
}
