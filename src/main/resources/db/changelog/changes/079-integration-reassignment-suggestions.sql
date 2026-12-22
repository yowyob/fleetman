--liquibase formatted sql

-- API d'intégration : suggestions de réaffectation (autre véhicule et/ou chauffeur pour une mission),
-- vérifiées par les règles FleetMan dès réception, puis appliquées ou écartées par le gestionnaire.

--changeset fleetman:079-integration-reassignment-suggestions
CREATE TABLE IF NOT EXISTS fleet.integration_reassignment_suggestions (
    id                    UUID PRIMARY KEY,
    client_id             UUID          NOT NULL REFERENCES fleet.integration_clients(id) ON DELETE CASCADE,
    trip_id               UUID          NOT NULL REFERENCES fleet.trips(id) ON DELETE CASCADE,
    fleet_id              UUID,
    suggested_vehicle_id  UUID,
    suggested_driver_id   UUID,
    reason                VARCHAR(1000) NOT NULL,
    confidence            NUMERIC(4,3),
    status                VARCHAR(20)   NOT NULL,
    -- [{ "rule", "passed", "code" }]
    checks                JSONB         NOT NULL DEFAULT '[]'::jsonb,
    expires_at            TIMESTAMP,
    decided_by            UUID,
    decided_at            TIMESTAMP,
    decision_note         VARCHAR(500),
    correlation_id        VARCHAR(100),
    created_at            TIMESTAMP     NOT NULL DEFAULT now(),
    CONSTRAINT ck_irs_status CHECK (status IN ('REJECTED_BY_RULES', 'PENDING_DECISION', 'APPLIED', 'DISMISSED', 'EXPIRED')),
    CONSTRAINT ck_irs_target CHECK (suggested_vehicle_id IS NOT NULL OR suggested_driver_id IS NOT NULL)
);
CREATE INDEX IF NOT EXISTS ix_irs_trip ON fleet.integration_reassignment_suggestions (trip_id);
CREATE INDEX IF NOT EXISTS ix_irs_fleet_status ON fleet.integration_reassignment_suggestions (fleet_id, status);
