--liquibase formatted sql

-- Check-list avant départ : le chauffeur (ou un gestionnaire à sa place) contrôle le véhicule
-- avant de partir. Une check-list par trajet (la dernière remplace la précédente), liée au
-- véhicule contrôlé : si le véhicule du trajet change, elle n'est plus valable. Un défaut grave
-- bloque le départ jusqu'à la décision du gestionnaire (départ autorisé ou véhicule immobilisé).
-- Sans check-list, seul un contournement motivé du gestionnaire permet le départ.

--changeset fleetman:080-trip-checklists
CREATE TABLE IF NOT EXISTS fleet.trip_checklists (
    id               UUID PRIMARY KEY,
    trip_id          UUID         NOT NULL REFERENCES fleet.trips(id) ON DELETE CASCADE,
    vehicle_id       UUID         NOT NULL,
    filled_by        UUID         NOT NULL,
    filled_by_role   VARCHAR(10)  NOT NULL,
    filled_at        TIMESTAMP    NOT NULL,
    result           VARCHAR(15)  NOT NULL,
    decision         VARCHAR(20),
    decided_by       UUID,
    decided_at       TIMESTAMP,
    decision_reason  VARCHAR(500),
    created_at       TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMP    NOT NULL DEFAULT NOW(),
    tenant_id        UUID,
    CONSTRAINT uq_trip_checklist_trip UNIQUE (trip_id),
    CONSTRAINT ck_trip_checklist_role CHECK (filled_by_role IN ('DRIVER', 'MANAGER')),
    CONSTRAINT ck_trip_checklist_result CHECK (result IN ('OK', 'MINOR_DEFECTS', 'MAJOR_DEFECTS')),
    CONSTRAINT ck_trip_checklist_decision CHECK (decision IS NULL OR decision IN ('AUTHORIZED', 'VEHICLE_IMMOBILIZED'))
);

CREATE TABLE IF NOT EXISTS fleet.trip_checklist_items (
    id             UUID PRIMARY KEY,
    checklist_id   UUID         NOT NULL REFERENCES fleet.trip_checklists(id) ON DELETE CASCADE,
    item_code      VARCHAR(30)  NOT NULL,
    status         VARCHAR(15)  NOT NULL,
    severity       VARCHAR(10),
    comment        VARCHAR(500),
    photo_url      VARCHAR(500),
    sort_order     INTEGER      NOT NULL DEFAULT 0,
    CONSTRAINT uq_trip_checklist_item UNIQUE (checklist_id, item_code),
    CONSTRAINT ck_trip_checklist_item_status CHECK (status IN ('OK', 'DEFECT', 'NOT_APPLICABLE')),
    CONSTRAINT ck_trip_checklist_item_severity CHECK (
        (status = 'DEFECT' AND severity IN ('MINOR', 'MAJOR')) OR (status <> 'DEFECT' AND severity IS NULL))
);
CREATE INDEX IF NOT EXISTS idx_trip_checklist_items_photo ON fleet.trip_checklist_items (photo_url)
    WHERE photo_url IS NOT NULL;

--changeset fleetman:080-trip-checklist-waiver
-- Départ sans check-list accordé par le gestionnaire : motif obligatoire, tracé.
ALTER TABLE fleet.trips
    ADD COLUMN IF NOT EXISTS checklist_waived_by     UUID,
    ADD COLUMN IF NOT EXISTS checklist_waived_at     TIMESTAMP,
    ADD COLUMN IF NOT EXISTS checklist_waived_reason VARCHAR(500);
