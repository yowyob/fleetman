package com.yowyob.fleet.infrastructure.config.migration;

import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Migration 088 sur une base PostgreSQL VIDE : toutes les migrations jusqu'à 087, données de test
 * (deux entreprises sur la même organisation de démo, une sur une autre), puis 088 ; contrôle des
 * colonnes, de la reprise et de la contrainte d'une organisation par entreprise.
 * <p>
 * Ne tourne que si {@code FLEETMAN_MIGRATION_DB_URL} est posée (base jetable, effacée au début),
 * par exemple : {@code docker run --rm -e POSTGRES_PASSWORD=x -e POSTGRES_USER=fleet_admin
 * -e POSTGRES_DB=fleetmig -p 127.0.0.1:55439:5432 postgres:15-alpine} puis
 * {@code FLEETMAN_MIGRATION_DB_URL=jdbc:postgresql://127.0.0.1:55439/fleetmig FLEETMAN_MIGRATION_DB_PASSWORD=x
 * ./mvnw test -Dtest=SsoCompanyMigrationIT}.
 */
class SsoCompanyMigrationIT {

    private static final String DEMO_ORG = "5e69f5c5-1f03-41cb-a4a3-d59188f73323";

    @Test
    void migration088_appliesOnACleanDatabase() throws Exception {
        String url = System.getenv("FLEETMAN_MIGRATION_DB_URL");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "FLEETMAN_MIGRATION_DB_URL non posée");
        DriverManagerDataSource ds = new DriverManagerDataSource(url,
                System.getenv().getOrDefault("FLEETMAN_MIGRATION_DB_USER", "fleet_admin"),
                System.getenv().getOrDefault("FLEETMAN_MIGRATION_DB_PASSWORD", ""));
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("DROP SCHEMA IF EXISTS fleet CASCADE");
        jdbc.execute("DROP SCHEMA IF EXISTS public CASCADE");
        jdbc.execute("CREATE SCHEMA public");

        // 1. Tout jusqu'à 087 (maître sans l'include 088, écrit à côté des classes de test).
        Path master = Path.of(getClass().getResource("/db/changelog/db.changelog-master.yaml").toURI());
        String text = Files.readString(master, StandardCharsets.UTF_8);
        int cut = text.indexOf("  # 88.");
        assertTrue(cut > 0, "include 088 absent du maître");
        Path pre = master.getParent().resolve("db.changelog-pre088-test.yaml");
        Files.writeString(pre, text.substring(0, cut), StandardCharsets.UTF_8);
        try {
            run(ds, "classpath:db/changelog/db.changelog-pre088-test.yaml");
        } finally {
            Files.deleteIfExists(pre);
        }

        // 2. Données : A (admin@fleetman.cm) 1 flotte sur l'org de démo, B 2 flottes sur l'org de démo, C sur une autre org.
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID c = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        company(jdbc, a, "admin-sso-test@fleetman.cm");
        company(jdbc, b, "b@x.cm");
        company(jdbc, c, "c@x.cm");
        fleet(jdbc, a, DEMO_ORG);
        fleet(jdbc, b, DEMO_ORG);
        fleet(jdbc, b, DEMO_ORG);
        fleet(jdbc, c, other.toString());
        UUID fleetC = jdbc.queryForObject("SELECT id FROM fleet.fleets WHERE company_id = ?", UUID.class, c);
        jdbc.update("INSERT INTO fleet.driver_registrations (id, fleet_id, first_name, last_name, phone, licence_number) "
                + "VALUES (?, ?, 'J', 'D', '+237600000000', 'LT 1')", UUID.randomUUID(), fleetC);

        // 3. Migration 088 (le maître complet).
        run(ds, "classpath:db/changelog/db.changelog-master.yaml");

        assertEquals(DEMO_ORG, jdbc.queryForObject("SELECT kernel_organization_id::text FROM fleet.companies WHERE id = ?", String.class, b),
                "l'organisation partagée va à l'entreprise qui y a le plus de flottes");
        assertNull(jdbc.queryForObject("SELECT kernel_organization_id FROM fleet.companies WHERE id = ?", UUID.class, a));
        assertEquals(other, jdbc.queryForObject("SELECT kernel_organization_id FROM fleet.companies WHERE id = ?", UUID.class, c));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM fleet.fleets WHERE kernel_agency_id IS NOT NULL", Integer.class));
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM fleet.fleets WHERE kernel_organization_id IS NOT NULL", Integer.class),
                "les anciennes organisations des flottes sont gardées (archive)");
        assertThrows(Exception.class, () -> jdbc.update("UPDATE fleet.companies SET kernel_organization_id = ?::uuid WHERE id = ?", DEMO_ORG, a),
                "une organisation = une entreprise");

        // Nouvelles tables et colonnes utilisables.
        UUID agency = UUID.randomUUID();
        jdbc.update("UPDATE fleet.fleets SET kernel_agency_id = ?, kernel_agency_sync_error = NULL, kernel_agency_synced_at = NOW() WHERE id = ?",
                agency, fleetC);
        jdbc.update("INSERT INTO fleet.manager_invitations (id, company_id, identifier, email, fleet_ids) VALUES (?, ?, 'j@x.cm', 'j@x.cm', ?)",
                UUID.randomUUID(), c, new UUID[] {fleetC});
        assertThrows(Exception.class, () -> jdbc.update(
                "INSERT INTO fleet.manager_invitations (id, company_id, identifier) VALUES (?, ?, 'J@X.cm')", UUID.randomUUID(), c),
                "une seule invitation en attente par personne");
        jdbc.update("INSERT INTO fleet.driver_registrations (id, fleet_id, first_name, last_name, licence_number, kernel_user_id) "
                + "VALUES (?, ?, 'K', 'L', 'LT 2', ?)", UUID.randomUUID(), fleetC, UUID.randomUUID());
        assertThrows(Exception.class, () -> jdbc.update("INSERT INTO fleet.driver_registrations (id, fleet_id, first_name, last_name, licence_number) "
                + "VALUES (?, ?, 'K', 'L', 'LT 3')", UUID.randomUUID(), fleetC), "contact ou compte One ID obligatoire");
        jdbc.update("INSERT INTO fleet.platform_super_admins (user_id) VALUES (?)", a);
    }

    private static void run(DriverManagerDataSource ds, String changeLog) throws Exception {
        SpringLiquibase lb = new SpringLiquibase();
        lb.setDataSource(ds);
        lb.setChangeLog(changeLog);
        lb.setDefaultSchema("fleet");
        lb.setLiquibaseSchema("public");
        lb.setResourceLoader(new DefaultResourceLoader());
        lb.afterPropertiesSet();
    }

    private static void company(JdbcTemplate jdbc, UUID id, String email) {
        jdbc.update("INSERT INTO fleet.users (id, username, email, is_active) VALUES (?, ?, ?, TRUE)", id, email, email);
        jdbc.update("INSERT INTO fleet.platform_admins (user_id) VALUES (?)", id);
        jdbc.update("INSERT INTO fleet.companies (id, name, subscription_status) VALUES (?, ?, 'ACTIVE')", id, email);
        // L'admin pilote aussi ses flottes (fleets.manager_id référence fleet_managers).
        jdbc.update("INSERT INTO fleet.fleet_managers (user_id, company_name, created_by_admin_id) VALUES (?, ?, ?)", id, email, id);
    }

    private static void fleet(JdbcTemplate jdbc, UUID company, String org) {
        jdbc.update("INSERT INTO fleet.fleets (id, manager_id, company_id, name, kernel_organization_id) VALUES (?, ?, ?, ?, ?::uuid)",
                UUID.randomUUID(), company, company, "F-" + UUID.randomUUID().toString().substring(0, 6), org);
    }
}
