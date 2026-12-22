--liquibase formatted sql

-- Équipage du trajet : jusqu'à 3 équipiers en plus du chauffeur principal (trips.driver_id).
-- CO_DRIVER : second chauffeur de la flotte (au plus un par trajet) ; ASSISTANT : chauffeur de la
-- flotte ou personne externe (nom + téléphone). Un retrait garde la ligne (removed_*) pour l'historique ;
-- seules les lignes sans removed_at composent l'équipage actuel.

--changeset fleetman:084-trip-crew
CREATE TABLE IF NOT EXISTS fleet.trip_crew (
    id              UUID PRIMARY KEY,
    trip_id         UUID         NOT NULL REFERENCES fleet.trips(id) ON DELETE CASCADE,
    role            VARCHAR(20)  NOT NULL,
    driver_id       UUID         REFERENCES fleet.users(id) ON DELETE SET NULL,
    full_name       VARCHAR(150) NOT NULL,
    phone           VARCHAR(30),
    added_by        UUID,
    created_at      TIMESTAMP    NOT NULL DEFAULT now(),
    removed_at      TIMESTAMP,
    removed_by      UUID,
    removal_reason  VARCHAR(500),
    tenant_id       UUID,
    CONSTRAINT ck_trip_crew_role CHECK (role IN ('CO_DRIVER', 'ASSISTANT')),
    CONSTRAINT ck_trip_crew_co_driver_is_driver CHECK (role <> 'CO_DRIVER' OR driver_id IS NOT NULL),
    CONSTRAINT ck_trip_crew_external_phone CHECK (driver_id IS NOT NULL OR phone IS NOT NULL)
);
CREATE INDEX IF NOT EXISTS ix_trip_crew_trip ON fleet.trip_crew (trip_id) WHERE removed_at IS NULL;
CREATE INDEX IF NOT EXISTS ix_trip_crew_driver ON fleet.trip_crew (driver_id) WHERE removed_at IS NULL AND driver_id IS NOT NULL;
-- Au plus un second chauffeur actif par trajet, et une même personne une seule fois.
CREATE UNIQUE INDEX IF NOT EXISTS ux_trip_crew_one_co_driver ON fleet.trip_crew (trip_id)
    WHERE removed_at IS NULL AND role = 'CO_DRIVER';
CREATE UNIQUE INDEX IF NOT EXISTS ux_trip_crew_driver_once ON fleet.trip_crew (trip_id, driver_id)
    WHERE removed_at IS NULL AND driver_id IS NOT NULL;
--rollback DROP TABLE IF EXISTS fleet.trip_crew;
