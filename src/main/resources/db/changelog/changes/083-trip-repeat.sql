--liquibase formatted sql

-- Trajets répétés : séries de trajets créées en une fois (même trame sur plusieurs dates)
-- et modèles de trajet nommés par flotte (trame enregistrée en JSONB, extensible).

--changeset fleetman:083-trip-repeat
CREATE TABLE IF NOT EXISTS fleet.trip_series (
    id              UUID PRIMARY KEY,
    fleet_id        UUID         NOT NULL REFERENCES fleet.fleets(id) ON DELETE CASCADE,
    source_trip_id  UUID         REFERENCES fleet.trips(id) ON DELETE SET NULL,
    -- Règle demandée : { "dates": [...] } ou { "rule": "DAILY|WEEKDAYS|DAYS_OF_WEEK", "daysOfWeek": [...], "from", "until" }
    rule            JSONB        NOT NULL DEFAULT '{}'::jsonb,
    created_by      UUID         NOT NULL,
    created_at      TIMESTAMP    NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS ix_trip_series_fleet ON fleet.trip_series (fleet_id);

ALTER TABLE fleet.trips ADD COLUMN IF NOT EXISTS series_id UUID REFERENCES fleet.trip_series(id) ON DELETE SET NULL;
CREATE INDEX IF NOT EXISTS ix_trips_series ON fleet.trips (series_id) WHERE series_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS fleet.trip_templates (
    id              UUID PRIMARY KEY,
    fleet_id        UUID         NOT NULL REFERENCES fleet.fleets(id) ON DELETE CASCADE,
    name            VARCHAR(80)  NOT NULL,
    -- Trame du trajet (lieu de départ, objet, durée, arrêts avec écarts, manifeste, ressources proposées,
    -- extensions) : voir TripBlueprint. Jamais de relevés ni d'exécution.
    content         JSONB        NOT NULL,
    source_trip_id  UUID         REFERENCES fleet.trips(id) ON DELETE SET NULL,
    created_by      UUID         NOT NULL,
    created_at      TIMESTAMP    NOT NULL DEFAULT now(),
    updated_at      TIMESTAMP    NOT NULL DEFAULT now(),
    active          BOOLEAN      NOT NULL DEFAULT TRUE
);
CREATE INDEX IF NOT EXISTS ix_trip_templates_fleet ON fleet.trip_templates (fleet_id) WHERE active;
CREATE UNIQUE INDEX IF NOT EXISTS ux_trip_templates_fleet_name ON fleet.trip_templates (fleet_id, lower(name)) WHERE active;
