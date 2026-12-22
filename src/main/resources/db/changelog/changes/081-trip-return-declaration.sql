--liquibase formatted sql

-- Clôture du trajet en deux temps : le chauffeur déclare son retour (relevés, photo du tableau de
-- bord, quantités rapportées), le gestionnaire valide tel quel, corrige puis valide (motif), ou
-- demande une correction (le chauffeur redéclare). Chaque déclaration est gardée pour l'historique :
-- les valeurs déclarées ne sont jamais écrasées, les valeurs corrigées sont rangées à part.
-- Nouveau statut de trajet RETURN_DECLARED : ressources libérées, chiffres (km, carburant) pris en
-- compte dans les statistiques seulement une fois le trajet COMPLETED.

--changeset fleetman:081-trip-return-declared-status
ALTER TABLE fleet.trips DROP CONSTRAINT IF EXISTS trips_status_check;
ALTER TABLE fleet.trips ADD CONSTRAINT trips_status_check
    CHECK (status IN ('SCHEDULED', 'DEPARTED', 'ARRIVED', 'RETURN_DECLARED', 'COMPLETED', 'CANCELLED', 'MISSED'));

--changeset fleetman:081-trip-return-declarations
CREATE TABLE IF NOT EXISTS fleet.trip_return_declarations (
    id                     UUID PRIMARY KEY,
    trip_id                UUID          NOT NULL REFERENCES fleet.trips(id) ON DELETE CASCADE,
    version                INTEGER       NOT NULL,
    declared_by            UUID          NOT NULL,
    declared_at            TIMESTAMP     NOT NULL DEFAULT now(),
    -- Valeurs déclarées par le chauffeur (jamais modifiées ensuite)
    returned_at            TIMESTAMP     NOT NULL,
    return_location        VARCHAR(255),
    return_lat             NUMERIC(10,7),
    return_lng             NUMERIC(10,7),
    return_km_index        NUMERIC(12,2) NOT NULL,
    return_fuel_index      NUMERIC(10,2) NOT NULL,
    dashboard_photo_url    VARCHAR(500)  NOT NULL,
    notes                  TEXT,
    -- [{ "detailId", "returnQuantity" }]
    detail_returns         JSONB         NOT NULL DEFAULT '[]'::jsonb,
    -- Calculs et signaux au moment de la déclaration
    computed_distance_km   NUMERIC(12,2),
    computed_fuel_consumed NUMERIC(10,2),
    gps_distance_km        NUMERIC(12,2),
    -- [{ "code", "message" }]
    signals                JSONB         NOT NULL DEFAULT '[]'::jsonb,
    -- Décision du gestionnaire
    status                 VARCHAR(30)   NOT NULL DEFAULT 'PENDING',
    reviewed_by            UUID,
    reviewed_at            TIMESTAMP,
    review_reason          TEXT,
    -- Valeurs retenues quand le gestionnaire corrige : { returnedAt, returnLocation, returnKmIndex, returnFuelIndex }
    corrected_values       JSONB,
    -- Rappel « retour à valider depuis 24 h » envoyé au gestionnaire (une fois par trajet)
    reminder_sent_at       TIMESTAMP,
    CONSTRAINT ck_trd_status CHECK (status IN ('PENDING', 'VALIDATED', 'CORRECTED', 'CORRECTION_REQUESTED')),
    CONSTRAINT ck_trd_km CHECK (return_km_index >= 0),
    CONSTRAINT ck_trd_fuel CHECK (return_fuel_index >= 0),
    CONSTRAINT uq_trd_trip_version UNIQUE (trip_id, version)
);
CREATE INDEX IF NOT EXISTS ix_trd_trip ON fleet.trip_return_declarations (trip_id, version DESC);
-- Une seule déclaration en attente par trajet.
CREATE UNIQUE INDEX IF NOT EXISTS uq_trd_trip_pending ON fleet.trip_return_declarations (trip_id) WHERE status = 'PENDING';
CREATE INDEX IF NOT EXISTS ix_trd_pending_reminder ON fleet.trip_return_declarations (declared_at)
    WHERE status = 'PENDING' AND reminder_sent_at IS NULL;
