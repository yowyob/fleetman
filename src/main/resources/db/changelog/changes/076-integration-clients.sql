--liquibase formatted sql

-- API d'intégration : applications clientes (machine à machine) et entreprises qui les autorisent.
-- Le secret n'est jamais stocké en clair : seule son empreinte SHA-256 est gardée (secret aléatoire
-- de 256 bits, montré une seule fois à la création).

--changeset fleetman:076-integration-clients
CREATE TABLE IF NOT EXISTS fleet.integration_clients (
    id            UUID PRIMARY KEY,
    client_id     VARCHAR(64)  NOT NULL,
    secret_hash   VARCHAR(64)  NOT NULL,
    name          VARCHAR(150) NOT NULL,
    system_name   VARCHAR(80)  NOT NULL,
    description   VARCHAR(500),
    scopes        VARCHAR(500) NOT NULL,
    active        BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by    UUID,
    created_at    TIMESTAMP    NOT NULL DEFAULT now(),
    revoked_at    TIMESTAMP,
    revoked_by    UUID,
    last_used_at  TIMESTAMP,
    secret_rotated_at TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS ux_integration_clients_client_id ON fleet.integration_clients (client_id);

CREATE TABLE IF NOT EXISTS fleet.integration_client_companies (
    client_id   UUID NOT NULL REFERENCES fleet.integration_clients(id) ON DELETE CASCADE,
    company_id  UUID NOT NULL REFERENCES fleet.companies(id) ON DELETE CASCADE,
    granted_by  UUID,
    granted_at  TIMESTAMP NOT NULL DEFAULT now(),
    PRIMARY KEY (client_id, company_id)
);
CREATE INDEX IF NOT EXISTS ix_integration_client_companies_company ON fleet.integration_client_companies (company_id);
