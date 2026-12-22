--liquibase formatted sql

-- API d'intégration : demandes d'affectation envoyées par les applications clientes.
-- Une demande reste PENDING jusqu'à la décision du gestionnaire (ACCEPTED crée la mission, REFUSED),
-- ou devient EXPIRED / CANCELLED. Les heures du créneau sont en heure du Cameroun (comme fleet.trips).

--changeset fleetman:077-integration-assignment-requests
CREATE TABLE IF NOT EXISTS fleet.integration_assignment_requests (
    id                     UUID PRIMARY KEY,
    client_id              UUID         NOT NULL REFERENCES fleet.integration_clients(id) ON DELETE CASCADE,
    external_ref           VARCHAR(100) NOT NULL,
    company_id             UUID         NOT NULL REFERENCES fleet.companies(id) ON DELETE CASCADE,
    fleet_id               UUID         NOT NULL REFERENCES fleet.fleets(id) ON DELETE CASCADE,
    slot_start             TIMESTAMP    NOT NULL,
    slot_end               TIMESTAMP    NOT NULL,
    preferred_vehicle_id   UUID,
    preferred_driver_id    UUID,
    -- { "object", "departureLocation", "stops": [ StopInput du contrat, avec ses "references" ] }
    mission                JSONB        NOT NULL,
    -- ExternalReference[] à attacher à la mission créée
    mission_references     JSONB        NOT NULL DEFAULT '[]'::jsonb,
    status                 VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    expires_at             TIMESTAMP    NOT NULL,
    vehicle_id             UUID,
    driver_id              UUID,
    trip_id                UUID REFERENCES fleet.trips(id) ON DELETE SET NULL,
    refusal_code           VARCHAR(30),
    refusal_reason         VARCHAR(500),
    decided_by             UUID,
    decided_at             TIMESTAMP,
    cancel_reason          VARCHAR(500),
    cancelled_at           TIMESTAMP,
    correlation_id         VARCHAR(100),
    created_at             TIMESTAMP    NOT NULL DEFAULT now(),
    updated_at             TIMESTAMP    NOT NULL DEFAULT now(),
    CONSTRAINT ck_iar_status CHECK (status IN ('PENDING', 'ACCEPTED', 'REFUSED', 'EXPIRED', 'CANCELLED')),
    CONSTRAINT ck_iar_slot CHECK (slot_end > slot_start)
);
CREATE UNIQUE INDEX IF NOT EXISTS ux_iar_client_external_ref ON fleet.integration_assignment_requests (client_id, external_ref);
CREATE INDEX IF NOT EXISTS ix_iar_fleet_status ON fleet.integration_assignment_requests (fleet_id, status);
CREATE INDEX IF NOT EXISTS ix_iar_pending_expiry ON fleet.integration_assignment_requests (expires_at) WHERE status = 'PENDING';
CREATE INDEX IF NOT EXISTS ix_iar_trip ON fleet.integration_assignment_requests (trip_id);
