package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.ports.out.ExternalOrganizationPort;
import com.yowyob.fleet.infrastructure.config.KernelTokenHolder;
import com.yowyob.fleet.infrastructure.config.security.SsoIdentityResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.Locale;
import java.util.UUID;

/**
 * Flotte = agence Kernel dans l'organisation de son entreprise (migration 088).
 * <p>
 * Création avec le jeton de l'appelant (l'admin de l'entreprise, propriétaire de son organisation
 * sur Yowyob One ID), puis, s'il manque ou si le Kernel le refuse, avec le jeton du compte
 * propriétaire. <b>Un échec Kernel ne fait pas échouer la création de la flotte</b> : la flotte reste
 * locale avec {@code kernel_agency_id} nul et le motif dans {@code kernel_agency_sync_error} ;
 * {@link #reconcile()} (désactivée par défaut) reprend plus tard.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FleetAgencyProvisioner {

    public record AgencyLink(UUID organizationId, UUID agencyId) {}

    private record PendingFleet(UUID id, String name, UUID companyId) {}

    private final ExternalOrganizationPort organizations;
    private final KernelTokenHolder ownerToken;
    private final DatabaseClient db;

    @Value("${application.kernel.organization-sync:true}")
    private boolean organizationSync = true;

    @Value("${application.kernel.agency-reconcile.enabled:false}")
    private boolean reconcileEnabled;

    @Value("${application.kernel.agency-reconcile.batch:20}")
    private int reconcileBatch = 20;

    public boolean isActive() {
        return organizationSync && organizations.isEnabled();
    }

    /** Crée l'agence de la flotte si possible ; vide (sans erreur) si la synchronisation est coupée ou échoue. */
    public Mono<AgencyLink> provision(UUID fleetId, String fleetName, UUID companyId) {
        if (!isActive() || fleetId == null) {
            return Mono.empty();
        }
        return companyOrganization(companyId)
                .flatMap(org -> createWithCallerThenOwner(org, command(fleetName))
                        .flatMap(agency -> link(fleetId, org, agency.id()).thenReturn(new AgencyLink(org, agency.id())))
                        .onErrorResume(e -> recordFailure(fleetId, e.getMessage()).then(Mono.<AgencyLink>empty())))
                .switchIfEmpty(Mono.defer(() -> companyOrganization(companyId).hasElement()
                        .flatMap(hasOrg -> Boolean.TRUE.equals(hasOrg) ? Mono.<AgencyLink>empty()
                                : recordFailure(fleetId, "Entreprise sans organisation Yowyob One ID : agence non créée")
                                        .then(Mono.<AgencyLink>empty()))));
    }

    /** Organisation Kernel de l'entreprise (fleet.companies.kernel_organization_id). */
    public Mono<UUID> companyOrganization(UUID companyId) {
        if (companyId == null) {
            return Mono.empty();
        }
        return db.sql("SELECT kernel_organization_id FROM fleet.companies WHERE id = :c")
                .bind("c", companyId)
                .map((row, meta) -> java.util.Optional.ofNullable(row.get("kernel_organization_id", UUID.class)))
                .one()
                .flatMap(Mono::justOrEmpty);
    }

    private Mono<ExternalOrganizationPort.AgencyInfo> createWithCallerThenOwner(
            UUID org, ExternalOrganizationPort.CreateAgencyCommand cmd) {
        Mono<ExternalOrganizationPort.AgencyInfo> withOwner = Mono.defer(() -> ownerToken.getValidAccessToken()
                .flatMap(token -> organizations.createAgency(org, cmd, token)));
        return SsoIdentityResolver.currentBearerToken()
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty())
                .flatMap(caller -> caller.isEmpty() ? withOwner
                        : organizations.createAgency(org, cmd, caller.get())
                                .onErrorResume(e -> {
                                    log.warn("⚠️ Agence refusée avec le jeton de l'appelant ({}), essai avec le compte propriétaire",
                                            e.getMessage());
                                    return withOwner;
                                }));
    }

    static ExternalOrganizationPort.CreateAgencyCommand command(String fleetName) {
        String name = fleetName == null || fleetName.isBlank() ? "Flotte" : fleetName.trim();
        return new ExternalOrganizationPort.CreateAgencyCommand(agencyCode(name), name, "Flotte FleetMan " + name, null, null);
    }

    static String agencyCode(String fleetName) {
        String normalized = java.text.Normalizer.normalize(fleetName.toUpperCase(Locale.ROOT), java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .replaceAll("[^A-Z0-9]", "-")
                .replaceAll("-+", "-")
                .replaceAll("^-|-$", "");
        if (normalized.isBlank()) {
            normalized = "FLOTTE";
        }
        if (normalized.length() > 16) {
            normalized = normalized.substring(0, 16);
        }
        return "FM-" + normalized + "-" + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT);
    }

    private Mono<Void> link(UUID fleetId, UUID org, UUID agencyId) {
        return db.sql("""
                        UPDATE fleet.fleets SET kernel_agency_id = :a, kernel_organization_id = :o,
                               kernel_agency_sync_error = NULL, kernel_agency_synced_at = :now
                        WHERE id = :f
                        """)
                .bind("a", agencyId).bind("o", org).bind("now", LocalDateTime.now()).bind("f", fleetId)
                .fetch().rowsUpdated()
                .doOnSuccess(n -> log.info("🏢 Flotte {} liée à l'agence Kernel {} (organisation {})", fleetId, agencyId, org))
                .then();
    }

    private Mono<Void> recordFailure(UUID fleetId, String message) {
        String why = message == null || message.isBlank() ? "Erreur Kernel inconnue" : message;
        log.warn("⚠️ Agence Kernel non créée pour la flotte {} : {} (flotte gardée en local, reprise possible)", fleetId, why);
        return db.sql("UPDATE fleet.fleets SET kernel_agency_sync_error = :e WHERE id = :f")
                .bind("e", why.length() > 500 ? why.substring(0, 500) : why)
                .bind("f", fleetId)
                .fetch().rowsUpdated()
                .then();
    }

    /** Ferme l'agence d'une flotte supprimée (meilleur effort). */
    public Mono<Void> close(UUID fleetId) {
        if (!isActive()) {
            return Mono.empty();
        }
        return db.sql("SELECT kernel_organization_id, kernel_agency_id FROM fleet.fleets WHERE id = :f")
                .bind("f", fleetId)
                .map((row, meta) -> new AgencyLink(row.get("kernel_organization_id", UUID.class),
                        row.get("kernel_agency_id", UUID.class)))
                .one()
                .filter(l -> l.organizationId() != null && l.agencyId() != null)
                .flatMap(l -> SsoIdentityResolver.currentBearerToken()
                        .switchIfEmpty(Mono.defer(ownerToken::getValidAccessToken))
                        .flatMap(token -> organizations.closeAgency(l.organizationId(), l.agencyId(),
                                "Flotte supprimée dans FleetMan", token)))
                .onErrorResume(e -> {
                    log.warn("⚠️ Fermeture de l'agence de la flotte {} ignorée : {}", fleetId, e.getMessage());
                    return Mono.empty();
                });
    }

    /**
     * Reprise des flottes sans agence (création Kernel échouée, ou flottes d'avant 088). Désactivée
     * par défaut ({@code KERNEL_AGENCY_RECONCILE=true}) : elle crée de vraies agences sur le noyau,
     * avec le jeton du compte propriétaire.
     */
    @Scheduled(fixedDelayString = "${application.kernel.agency-reconcile.delay-ms:900000}", initialDelay = 120000)
    public void scheduledReconcile() {
        if (!reconcileEnabled) {
            return;
        }
        reconcile().subscribe(n -> log.info("🏢 Reprise des agences : {} flotte(s) reliée(s)", n),
                e -> log.warn("⚠️ Reprise des agences interrompue : {}", e.getMessage()));
    }

    /** Nombre de flottes reliées à une agence pendant ce passage. */
    public Mono<Long> reconcile() {
        if (!isActive()) {
            return Mono.just(0L);
        }
        return db.sql("""
                        SELECT f.id, f.name, f.company_id FROM fleet.fleets f
                        JOIN fleet.companies c ON c.id = f.company_id
                        WHERE f.deleted_at IS NULL AND f.kernel_agency_id IS NULL AND c.kernel_organization_id IS NOT NULL
                        ORDER BY f.created_at
                        LIMIT :n
                        """)
                .bind("n", reconcileBatch)
                .map((row, meta) -> new PendingFleet(row.get("id", UUID.class), row.get("name", String.class),
                        row.get("company_id", UUID.class)))
                .all()
                .concatMap(f -> provision(f.id(), f.name(), f.companyId()))
                .count();
    }
}
