--liquibase formatted sql

-- API d'intégration : identifiants d'autres systèmes attachés à une mission ou à un de ses arrêts
-- ({ system, type, id } du contrat). Chaque application ne remplace que ses propres références.

--changeset fleetman:078-integration-external-references
CREATE TABLE IF NOT EXISTS fleet.integration_external_references (
    id          UUID PRIMARY KEY,
    trip_id     UUID         NOT NULL REFERENCES fleet.trips(id) ON DELETE CASCADE,
    stop_id     UUID REFERENCES fleet.trip_stops(id) ON DELETE CASCADE,
    client_id   UUID         NOT NULL REFERENCES fleet.integration_clients(id) ON DELETE CASCADE,
    system      VARCHAR(80)  NOT NULL,
    ref_type    VARCHAR(50)  NOT NULL,
    ref_id      VARCHAR(200) NOT NULL,
    created_at  TIMESTAMP    NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS ix_ier_trip ON fleet.integration_external_references (trip_id);
CREATE INDEX IF NOT EXISTS ix_ier_stop ON fleet.integration_external_references (stop_id) WHERE stop_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS ix_ier_lookup ON fleet.integration_external_references (system, ref_type, ref_id);
