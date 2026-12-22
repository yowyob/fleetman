--liquibase formatted sql

-- Frais rattachés au trajet : une dépense peut être liée au trajet pendant lequel elle a été engagée
-- (péage, stationnement, repas, hébergement, amende, plein, incident). Nouveaux types manuels :
-- PARKING (stationnement), MEAL (repas, frais de route), LODGING (hébergement).

--changeset fleetman:082-trip-expenses
ALTER TABLE fleet.expenses ADD COLUMN IF NOT EXISTS trip_id UUID;

ALTER TABLE fleet.expenses DROP CONSTRAINT IF EXISTS expenses_trip_id_fkey;
ALTER TABLE fleet.expenses
    ADD CONSTRAINT expenses_trip_id_fkey FOREIGN KEY (trip_id) REFERENCES fleet.trips(id) ON DELETE SET NULL;

CREATE INDEX IF NOT EXISTS idx_expenses_trip_id ON fleet.expenses (trip_id) WHERE trip_id IS NOT NULL;

ALTER TABLE fleet.expenses DROP CONSTRAINT IF EXISTS expenses_expense_type_check;
ALTER TABLE fleet.expenses
    ADD CONSTRAINT expenses_expense_type_check CHECK (expense_type IN
        ('FUEL', 'MAINTENANCE', 'INCIDENT', 'FINE', 'TOLL', 'PARKING', 'MEAL', 'LODGING', 'OTHER'));

-- Reprise de l'existant : coûts d'incident rattachés au trajet de leur dossier.
UPDATE fleet.expenses e SET trip_id = c.trip_id
FROM fleet.incident_cases c
WHERE e.trip_id IS NULL AND e.source_id = c.incident_id AND c.trip_id IS NOT NULL;

-- Reprise de l'existant : pleins faits pendant un trajet du véhicule (entre le départ réel et le retour).
UPDATE fleet.expenses e SET trip_id = (
    SELECT t.id FROM fleet.trips t
    WHERE t.vehicle_id = r.vehicle_id AND t.deleted_at IS NULL
      AND t.status IN ('DEPARTED', 'ARRIVED', 'RETURN_DECLARED', 'COMPLETED')
      AND COALESCE(t.departure_registered_at, t.start_date + t.start_time) <= r.recharge_date_time
      AND (t.status IN ('DEPARTED', 'ARRIVED')
           OR r.recharge_date_time <= COALESCE(t.end_date + t.end_time, t.return_registered_at))
    ORDER BY COALESCE(t.departure_registered_at, t.start_date + t.start_time) DESC
    LIMIT 1)
FROM fleet.fuel_recharges r
WHERE e.trip_id IS NULL AND e.expense_type = 'FUEL' AND e.source_id = r.id;
