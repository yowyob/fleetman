--liquibase formatted sql

-- Remorque légère : petite remorque qu'un pickup peut tracter (permis B). Le camion et le tracteur
-- routier tractent les deux sortes de remorques. Ajoutée à côté du type TRAILER existant, même tenant.
-- Base neuve (types pas encore créés) : rien ici, le chargeur initial crée tous les types.

--changeset fleetman:086-light-trailer-type
INSERT INTO fleet.vehicle_types (id, code, label, description, tenant_id, required_license_category)
SELECT gen_random_uuid(), 'LIGHT_TRAILER', 'Remorque légère', 'Petite remorque, tractable par un pickup', t.tenant_id, 'B'
FROM fleet.vehicle_types t
WHERE t.code = 'TRAILER'
  AND NOT EXISTS (SELECT 1 FROM fleet.vehicle_types WHERE code = 'LIGHT_TRAILER');
