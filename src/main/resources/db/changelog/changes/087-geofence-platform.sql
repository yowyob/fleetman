--liquibase formatted sql

-- Géofencing par l'API Geofence (13.49.68.169) : FleetMan garde la géométrie des zones de chaque
-- flotte et la pousse sur l'objet distant de chaque véhicule ; Geofence évalue les positions et
-- renvoie les alertes (webhook signé ou lecture périodique).
-- Les anciennes lignes de geofence_zones (identifiants de l'ancien moteur, sans géométrie) restent
-- telles quelles : shape IS NULL, elles sont ignorées.

--changeset fleetman:087-geofence-zone-geometry
ALTER TABLE fleet.geofence_zones
    ADD COLUMN IF NOT EXISTS name        VARCHAR(120),
    ADD COLUMN IF NOT EXISTS shape       VARCHAR(10),
    ADD COLUMN IF NOT EXISTS center_lat  DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS center_lng  DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS radius_m    DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS vertices    TEXT,
    ADD COLUMN IF NOT EXISTS alert_on    VARCHAR(10),
    ADD COLUMN IF NOT EXISTS active      BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN IF NOT EXISTS updated_at  TIMESTAMP,
    ADD COLUMN IF NOT EXISTS tenant_id   UUID;
ALTER TABLE fleet.geofence_zones DROP CONSTRAINT IF EXISTS ck_geofence_zone_shape;
ALTER TABLE fleet.geofence_zones ADD CONSTRAINT ck_geofence_zone_shape
    CHECK (shape IS NULL OR (shape = 'CIRCLE' AND center_lat IS NOT NULL AND center_lng IS NOT NULL AND radius_m > 0)
                          OR (shape = 'POLYGON' AND vertices IS NOT NULL));
ALTER TABLE fleet.geofence_zones DROP CONSTRAINT IF EXISTS ck_geofence_zone_alert_on;
ALTER TABLE fleet.geofence_zones ADD CONSTRAINT ck_geofence_zone_alert_on
    CHECK (alert_on IS NULL OR alert_on IN ('EXIT', 'ENTRY'));
-- Le nom sert à rattacher une alerte à sa zone : unique dans la flotte.
CREATE UNIQUE INDEX IF NOT EXISTS ux_geofence_zone_fleet_name
    ON fleet.geofence_zones (fleet_id, lower(name)) WHERE shape IS NOT NULL;
--rollback DROP INDEX IF EXISTS fleet.ux_geofence_zone_fleet_name;

--changeset fleetman:087-geofence-vehicle-links
-- Un véhicule suivi = un objet Geofence. La clé du dispositif (dev_) n'autorise que l'envoi de
-- mesures pour cet objet ; elle est chiffrée (AES-GCM, GEOFENCE_DEVICE_KEY_SECRET).
CREATE TABLE IF NOT EXISTS fleet.geofence_vehicle_links (
    vehicle_id          UUID PRIMARY KEY REFERENCES fleet.vehicles(id) ON DELETE CASCADE,
    remote_object_id    VARCHAR(64)  NOT NULL UNIQUE,
    device_key_enc      TEXT         NOT NULL,
    gps_parameter_id    VARCHAR(64)  NOT NULL,
    speed_parameter_id  VARCHAR(64),
    synced_fleet_id     UUID,
    zones_dirty         BOOLEAN      NOT NULL DEFAULT TRUE,
    zones_synced_at     TIMESTAMP,
    last_position_at    TIMESTAMP,
    last_error          VARCHAR(500),
    created_at          TIMESTAMP    NOT NULL DEFAULT now(),
    tenant_id           UUID
);
CREATE INDEX IF NOT EXISTS ix_geofence_links_fleet ON fleet.geofence_vehicle_links (synced_fleet_id);
--rollback DROP TABLE IF EXISTS fleet.geofence_vehicle_links;

--changeset fleetman:087-geofence-alerts
-- Alertes reçues de Geofence, une ligne par alerte distante (remote_alert_id : idempotence du
-- webhook et de la lecture périodique). duplicate : même véhicule, même type, même zone dans les
-- 15 minutes précédentes (Geofence peut répéter une sortie de zone à chaque position) : gardée pour
-- l'historique, sans notification.
CREATE TABLE IF NOT EXISTS fleet.geofence_alerts (
    id               UUID PRIMARY KEY,
    remote_alert_id  VARCHAR(64)  NOT NULL UNIQUE,
    vehicle_id       UUID REFERENCES fleet.vehicles(id) ON DELETE CASCADE,
    fleet_id         UUID REFERENCES fleet.fleets(id) ON DELETE SET NULL,
    trip_id          UUID REFERENCES fleet.trips(id) ON DELETE SET NULL,
    zone_id          UUID,
    kind             VARCHAR(20)  NOT NULL,
    zone_name        VARCHAR(120),
    severity         VARCHAR(20),
    trigger_value    VARCHAR(120),
    message          VARCHAR(500) NOT NULL,
    source_message   VARCHAR(500),
    duplicate        BOOLEAN      NOT NULL DEFAULT FALSE,
    occurred_at      TIMESTAMP    NOT NULL,
    received_at      TIMESTAMP    NOT NULL DEFAULT now(),
    read_at          TIMESTAMP,
    read_by          UUID,
    tenant_id        UUID,
    CONSTRAINT ck_geofence_alert_kind CHECK (kind IN ('ZONE_EXIT', 'ZONE_ENTRY', 'SPEED', 'OTHER'))
);
CREATE INDEX IF NOT EXISTS ix_geofence_alerts_fleet ON fleet.geofence_alerts (fleet_id, occurred_at DESC);
CREATE INDEX IF NOT EXISTS ix_geofence_alerts_vehicle ON fleet.geofence_alerts (vehicle_id, kind, occurred_at DESC);
--rollback DROP TABLE IF EXISTS fleet.geofence_alerts;
