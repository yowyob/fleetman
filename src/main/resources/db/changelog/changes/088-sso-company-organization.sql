--liquibase formatted sql

-- Yowyob One ID (SSO) : entreprise = organisation Kernel, flotte = agence de cette organisation.
--   * fleet.companies.kernel_organization_id : l'organisation Kernel de l'entreprise (créée par
--     l'entreprise sur Yowyob One ID, plus par FleetMan). Reprise depuis les flottes existantes.
--   * fleet.fleets.kernel_agency_id : l'agence Kernel de la flotte (créée par FleetMan dans
--     l'organisation de l'entreprise). Nulle tant que l'agence n'a pas pu être créée : l'erreur est
--     gardée dans kernel_agency_sync_error pour la reprise (FleetAgencyProvisioner.reconcile).
--   * fleets.kernel_organization_id reste en place : pour une flotte créée après 088 c'est
--     l'organisation de l'entreprise ; avant 088, l'ancienne organisation propre à la flotte (archive).
--   * fleet.platform_super_admins : marqueur local du super-admin (les jetons One ID ne portent pas
--     forcément le rôle FLEET_SUPER_ADMIN).
--   * fleet.manager_invitations : invitation d'une personne One ID existante comme gestionnaire.
--   * fleet.driver_registrations.kernel_user_id : demande d'un chauffeur déjà connecté par One ID
--     (pas de code d'activation, le compte existe déjà).
-- Les sites (siège, dépôts, ateliers : fleet.company_sites) restent locaux, jamais synchronisés.

--changeset fleetman:088-company-kernel-organization
ALTER TABLE fleet.companies ADD COLUMN IF NOT EXISTS kernel_organization_id UUID;
CREATE UNIQUE INDEX IF NOT EXISTS uq_companies_kernel_organization
    ON fleet.companies (kernel_organization_id) WHERE kernel_organization_id IS NOT NULL;
COMMENT ON COLUMN fleet.companies.kernel_organization_id IS
    'Organisation Kernel (Yowyob One ID) de l''entreprise. Une organisation = une entreprise FleetMan.';

--changeset fleetman:088-company-kernel-organization-backfill
-- Organisation la plus fréquente parmi les flottes de chaque entreprise. Si plusieurs entreprises
-- pointent sur la même organisation (données de démo : toutes les flottes sur 5e69f5c5...), elle va à
-- celle qui y a le plus de flottes, à égalité à admin@fleetman.cm, puis à la plus ancienne.
WITH counts AS (
    SELECT f.company_id, f.kernel_organization_id AS org, COUNT(*) AS n
    FROM fleet.fleets f
    WHERE f.company_id IS NOT NULL AND f.kernel_organization_id IS NOT NULL AND f.deleted_at IS NULL
    GROUP BY f.company_id, f.kernel_organization_id
), best_per_company AS (
    SELECT DISTINCT ON (company_id) company_id, org, n
    FROM counts ORDER BY company_id, n DESC, org
), owner_per_org AS (
    SELECT DISTINCT ON (b.org) b.org, b.company_id
    FROM best_per_company b
    JOIN fleet.companies c ON c.id = b.company_id
    LEFT JOIN fleet.users u ON u.id = c.id
    ORDER BY b.org, b.n DESC, (COALESCE(u.email, '') = 'admin@fleetman.cm') DESC, c.created_at
)
UPDATE fleet.companies c SET kernel_organization_id = o.org
FROM owner_per_org o
WHERE c.id = o.company_id AND c.kernel_organization_id IS NULL;

-- Organisation de démo du noyau de dev : à l'entreprise de démo si personne ne l'a reprise.
UPDATE fleet.companies c SET kernel_organization_id = '5e69f5c5-1f03-41cb-a4a3-d59188f73323'
WHERE c.kernel_organization_id IS NULL
  AND c.id = (SELECT u.id FROM fleet.users u WHERE u.email = 'admin@fleetman.cm' AND u.deleted_at IS NULL LIMIT 1)
  AND NOT EXISTS (SELECT 1 FROM fleet.companies x
                  WHERE x.kernel_organization_id = '5e69f5c5-1f03-41cb-a4a3-d59188f73323');

--changeset fleetman:088-fleet-kernel-agency
ALTER TABLE fleet.fleets
    ADD COLUMN IF NOT EXISTS kernel_agency_id        UUID,
    ADD COLUMN IF NOT EXISTS kernel_agency_sync_error VARCHAR(500),
    ADD COLUMN IF NOT EXISTS kernel_agency_synced_at  TIMESTAMP;
CREATE UNIQUE INDEX IF NOT EXISTS uq_fleets_kernel_agency
    ON fleet.fleets (kernel_agency_id) WHERE kernel_agency_id IS NOT NULL;
COMMENT ON COLUMN fleet.fleets.kernel_agency_id IS
    'Agence Kernel de la flotte, dans l''organisation de son entreprise (companies.kernel_organization_id).';
COMMENT ON COLUMN fleet.fleets.kernel_organization_id IS
    'Après 088 : organisation de l''entreprise qui contient l''agence. Avant 088 : organisation propre à la flotte (archive).';

--changeset fleetman:088-platform-super-admins
CREATE TABLE IF NOT EXISTS fleet.platform_super_admins (
    user_id    UUID PRIMARY KEY REFERENCES fleet.users(id) ON DELETE CASCADE,
    created_at TIMESTAMP NOT NULL DEFAULT NOW()
);
INSERT INTO fleet.platform_super_admins (user_id)
SELECT id FROM fleet.users
WHERE (id = '2c9a43d2-8406-4860-b33b-f7ba989885ba' OR email = 'superadmin@fleetman.cm') AND deleted_at IS NULL
ON CONFLICT (user_id) DO NOTHING;

--changeset fleetman:088-manager-invitations
CREATE TABLE IF NOT EXISTS fleet.manager_invitations (
    id                   UUID PRIMARY KEY,
    company_id           UUID NOT NULL REFERENCES fleet.companies(id) ON DELETE CASCADE,
    identifier           VARCHAR(255) NOT NULL,
    email                VARCHAR(255),
    first_name           VARCHAR(100),
    last_name            VARCHAR(100),
    phone                VARCHAR(30),
    fleet_ids            UUID[] NOT NULL DEFAULT '{}',
    status               VARCHAR(20) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'ACCEPTED', 'CANCELLED')),
    kernel_user_id       UUID,
    kernel_membership_id UUID,
    kernel_sync_error    VARCHAR(500),
    invited_by           UUID,
    accepted_user_id     UUID,
    accepted_at          TIMESTAMP,
    created_at           TIMESTAMP NOT NULL DEFAULT NOW(),
    tenant_id            UUID
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_manager_invitation_pending
    ON fleet.manager_invitations (company_id, LOWER(identifier)) WHERE status = 'PENDING';
CREATE INDEX IF NOT EXISTS ix_manager_invitations_email
    ON fleet.manager_invitations (LOWER(email)) WHERE status = 'PENDING';
CREATE INDEX IF NOT EXISTS ix_manager_invitations_kernel_user
    ON fleet.manager_invitations (kernel_user_id) WHERE status = 'PENDING';

--changeset fleetman:088-driver-registration-sso
ALTER TABLE fleet.driver_registrations ADD COLUMN IF NOT EXISTS kernel_user_id UUID;
ALTER TABLE fleet.driver_registrations DROP CONSTRAINT IF EXISTS ck_driver_registrations_contact;
ALTER TABLE fleet.driver_registrations ADD CONSTRAINT ck_driver_registrations_contact
    CHECK (phone IS NOT NULL OR email IS NOT NULL OR kernel_user_id IS NOT NULL);
CREATE INDEX IF NOT EXISTS ix_driver_registrations_kernel_user
    ON fleet.driver_registrations (kernel_user_id) WHERE kernel_user_id IS NOT NULL;
COMMENT ON COLUMN fleet.driver_registrations.kernel_user_id IS
    'Compte Yowyob One ID du demandeur (demande faite connecté) : l''acceptation rattache ce compte, sans code d''activation.';
