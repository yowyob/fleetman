--liquibase formatted sql

-- Attelage d'une remorque à un trajet : la remorque (type TRAILER) ne roule jamais seule, elle est
-- attelée au véhicule tracteur du trajet (camion ou tracteur routier). Une remorque par trajet au plus.
-- La check-list avant départ retient la remorque contrôlée : si la remorque change (ou est dételée),
-- la check-list n'est plus valable, comme pour un changement de véhicule.

--changeset fleetman:085-trip-trailer
ALTER TABLE fleet.trips
    ADD COLUMN IF NOT EXISTS trailer_id UUID REFERENCES fleet.vehicles(id);
ALTER TABLE fleet.trips
    ADD CONSTRAINT ck_trip_trailer_not_vehicle CHECK (trailer_id IS NULL OR trailer_id <> vehicle_id);
CREATE INDEX IF NOT EXISTS idx_trips_trailer ON fleet.trips (trailer_id) WHERE trailer_id IS NOT NULL;

--changeset fleetman:085-trip-checklist-trailer
ALTER TABLE fleet.trip_checklists
    ADD COLUMN IF NOT EXISTS trailer_id UUID;
