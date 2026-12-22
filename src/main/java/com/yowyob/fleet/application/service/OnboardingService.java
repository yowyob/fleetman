package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.OnboardingException;
import com.yowyob.fleet.domain.model.BillingCycle;
import com.yowyob.fleet.domain.model.FleetRole;
import com.yowyob.fleet.domain.model.SsoIdentity;
import com.yowyob.fleet.domain.ports.out.ExternalOrganizationPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Accueil d'une personne connectée par Yowyob One ID (contrat SSO, agent D).
 * <p>
 * États rendus par {@link #status} :
 * <ul>
 *   <li>{@code READY} : la personne a un rôle FleetMan (local ou dans son jeton) ;</li>
 *   <li>{@code NEEDS_COMPANY} : son organisation (jeton) est inconnue de FleetMan : elle peut
 *       activer FleetMan pour son entreprise ({@link #activateCompany}) ;</li>
 *   <li>{@code PENDING_APPROVAL} : entreprise activée, en attente de validation par le super-admin
 *       (même circuit que l'inscription publique) ;</li>
 *   <li>{@code NO_ACCESS} : organisation connue mais aucun rôle (gestionnaire pas encore invité,
 *       chauffeur dont la demande est en attente...), ou pas d'organisation dans la session.
 *       {@code reason} précise : NOT_INVITED, DRIVER_REQUEST_PENDING, NO_ORGANIZATION, REJECTED.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OnboardingService {

    public enum State { READY, NEEDS_COMPANY, PENDING_APPROVAL, NO_ACCESS }

    public record Status(State state, UUID organizationId, String organizationName, String role, String reason,
                         UUID companyId) {}

    public record ActivateCompanyCommand(String companyName, String firstName, String lastName, String phone,
                                         String legalForm, String registrationNumber, String taxId, String sector,
                                         String address, String city, String country,
                                         UUID requestedPlanId, BillingCycle requestedBillingCycle,
                                         List<SubscriptionRegistrationService.DocumentInput> documents) {}

    private record CompanyRow(UUID id, String name, String approvalStatus) {}

    private final DatabaseClient db;
    private final LocalRoleService localRoles;
    private final ManagerInvitationService invitations;
    private final SsoLocalAccounts accounts;
    private final CompanyService companies;
    private final SubscriptionRegistrationService registrations;
    private final ExternalOrganizationPort organizations;

    public Mono<Status> status(SsoIdentity who) {
        return status(who, Set.of());
    }

    /** @param tokenRoles rôles FleetMan déjà portés par le jeton (connexion par mot de passe, rôles Kernel). */
    public Mono<Status> status(SsoIdentity who, Set<FleetRole> tokenRoles) {
        UUID me = who.principalId() != null ? who.principalId() : who.kernelUserId();
        return localRoles.localRoles(me)
                .map(local -> {
                    java.util.EnumSet<FleetRole> all = java.util.EnumSet.noneOf(FleetRole.class);
                    all.addAll(local);
                    if (tokenRoles != null) all.addAll(tokenRoles);
                    return all;
                })
                .flatMap(roles -> !roles.isEmpty() ? ready(who, roles)
                        : ownCompany(me).flatMap(c -> companyStatus(who, c))
                        .switchIfEmpty(Mono.defer(() -> invitations.claim(who)
                                .flatMap(inv -> ready(who, Set.of(FleetRole.FLEET_MANAGER)))))
                        .switchIfEmpty(Mono.defer(() -> withoutRole(who))));
    }

    private Mono<Status> ready(SsoIdentity who, Set<FleetRole> roles) {
        FleetRole primary = LocalRoleService.primary(roles);
        UUID me = who.principalId() != null ? who.principalId() : who.kernelUserId();
        return companyOf(me)
                .map(c -> new Status(State.READY, c.organizationId != null ? c.organizationId : who.organizationId(),
                        c.name, primary != null ? primary.name() : null, null, c.id))
                .defaultIfEmpty(new Status(State.READY, who.organizationId(), null,
                        primary != null ? primary.name() : null, null, null));
    }

    private Mono<Status> companyStatus(SsoIdentity who, CompanyRow c) {
        UUID org = who.organizationId();
        return companyOrganization(c.id()).map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                .map(o -> {
                    UUID organizationId = o.orElse(org);
                    if ("REJECTED".equals(c.approvalStatus())) {
                        return new Status(State.NO_ACCESS, organizationId, c.name(), null, "REJECTED", c.id());
                    }
                    return new Status(State.PENDING_APPROVAL, organizationId, c.name(), FleetRole.FLEET_ADMIN.name(), null, c.id());
                });
    }

    private Mono<Status> withoutRole(SsoIdentity who) {
        Mono<Boolean> driverRequest = who.kernelUserId() == null ? Mono.just(false) : db.sql("""
                        SELECT COUNT(*) AS n FROM fleet.driver_registrations
                        WHERE kernel_user_id = :u AND status = 'PENDING'
                        """)
                .bind("u", who.kernelUserId())
                .map((row, meta) -> row.get("n", Long.class)).one().map(n -> n != null && n > 0).defaultIfEmpty(false);
        return driverRequest.flatMap(pending -> {
            if (Boolean.TRUE.equals(pending)) {
                return Mono.just(new Status(State.NO_ACCESS, who.organizationId(), null, null, "DRIVER_REQUEST_PENDING", null));
            }
            if (who.organizationId() == null) {
                return Mono.just(new Status(State.NO_ACCESS, null, null, null, "NO_ORGANIZATION", null));
            }
            return companyByOrganization(who.organizationId())
                    .map(c -> new Status(State.NO_ACCESS, who.organizationId(), c.name(), null, "NOT_INVITED", c.id()))
                    .switchIfEmpty(Mono.defer(() -> organizationName(who)
                            .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                            .map(name -> new Status(State.NEEDS_COMPANY, who.organizationId(), name.orElse(null),
                                    null, null, null))));
        });
    }

    /**
     * Active FleetMan pour l'organisation du jeton : compte local de la personne (administrateur),
     * entreprise liée à l'organisation, plan demandé ou Découverte, en attente de validation du
     * super-admin avec ses pièces (mêmes règles que l'inscription publique).
     */
    public Mono<Status> activateCompany(SsoIdentity who, ActivateCompanyCommand cmd) {
        UUID org = who.organizationId();
        if (org == null) {
            return Mono.error(OnboardingException.noOrganization());
        }
        String invalidDocs = SubscriptionRegistrationService.documentsError(cmd.documents());
        if (invalidDocs != null) {
            return Mono.error(OnboardingException.invalid(invalidDocs));
        }
        if (cmd.phone() == null || cmd.phone().isBlank()) {
            return Mono.error(OnboardingException.invalid("Le téléphone est obligatoire."));
        }
        UUID me = who.principalId() != null ? who.principalId() : who.kernelUserId();
        return companyByOrganization(org).hasElement()
                .flatMap(taken -> Boolean.TRUE.equals(taken) ? Mono.<Void>error(OnboardingException.organizationTaken()) : Mono.<Void>empty())
                .then(localRoles.localRoles(me))
                .flatMap(roles -> roles.isEmpty() ? ownCompany(me).hasElement() : Mono.just(true))
                .flatMap(member -> Boolean.TRUE.equals(member) ? Mono.<Void>error(OnboardingException.alreadyMember()) : Mono.<Void>empty())
                .then(Mono.defer(() -> organizationName(who).defaultIfEmpty("")))
                .flatMap(orgName -> {
                    String name = cmd.companyName() != null && !cmd.companyName().isBlank() ? cmd.companyName().trim()
                            : !orgName.isBlank() ? orgName : null;
                    if (name == null) {
                        return Mono.error(OnboardingException.invalid("Le nom de l'entreprise est obligatoire."));
                    }
                    return accounts.ensure(new SsoLocalAccounts.Person(who.kernelUserId(), who.email(), who.username(),
                                    cmd.firstName(), cmd.lastName(), cmd.phone(), who.tenantId()), "PENDING")
                            .flatMap(user -> markPending(user.getId())
                                    .then(requestedPlan(cmd.requestedPlanId()))
                                    .flatMap(plan -> companies.createPending(user.getId(), name, plan.orElse(null),
                                            cmd.requestedBillingCycle() != null ? cmd.requestedBillingCycle() : BillingCycle.MONTHLY))
                                    .then(linkCompany(user.getId(), org, cmd, who))
                                    .then(registrations.saveDocuments(user.getId(), cmd.documents()))
                                    .doOnSuccess(v -> log.info("🏢 FleetMan activé (en attente) pour l'organisation {} : entreprise {}",
                                            org, user.getId()))
                                    .thenReturn(new Status(State.PENDING_APPROVAL, org, name, FleetRole.FLEET_ADMIN.name(),
                                            null, user.getId())));
                });
    }

    private Mono<java.util.Optional<UUID>> requestedPlan(UUID requested) {
        if (requested != null) {
            return Mono.just(java.util.Optional.of(requested));
        }
        return companies.firstFreePlan().map(p -> java.util.Optional.of(p.getId()))
                .defaultIfEmpty(java.util.Optional.empty());
    }

    /** Inscription en attente, compte actif : le jeton reste accepté, aucun rôle n'est donné avant validation. */
    private Mono<Void> markPending(UUID userId) {
        return db.sql("UPDATE fleet.users SET approval_status = 'PENDING', is_active = TRUE WHERE id = :u")
                .bind("u", userId).fetch().rowsUpdated().then();
    }

    private Mono<Void> linkCompany(UUID companyId, UUID org, ActivateCompanyCommand cmd, SsoIdentity who) {
        var spec = db.sql("""
                        UPDATE fleet.companies SET kernel_organization_id = :org,
                            legal_name = COALESCE(:legalName, legal_name), legal_form = COALESCE(:legalForm, legal_form),
                            registration_number = COALESCE(:rccm, registration_number), tax_id = COALESCE(:niu, tax_id),
                            sector = COALESCE(:sector, sector), address = COALESCE(:address, address),
                            city = COALESCE(:city, city), country = COALESCE(:country, country),
                            contact_phone = COALESCE(:phone, contact_phone), contact_email = COALESCE(:email, contact_email),
                            tenant_id = COALESCE(:tenant, tenant_id), updated_at = NOW()
                        WHERE id = :id
                        """)
                .bind("org", org).bind("id", companyId);
        spec = text(spec, "legalName", cmd.companyName());
        spec = text(spec, "legalForm", cmd.legalForm());
        spec = text(spec, "rccm", cmd.registrationNumber());
        spec = text(spec, "niu", cmd.taxId());
        spec = text(spec, "sector", cmd.sector());
        spec = text(spec, "address", cmd.address());
        spec = text(spec, "city", cmd.city());
        spec = text(spec, "country", cmd.country() != null && cmd.country().trim().length() == 2
                ? cmd.country().trim().toUpperCase(java.util.Locale.ROOT) : null);
        spec = text(spec, "phone", cmd.phone());
        spec = text(spec, "email", who.email());
        spec = who.tenantId() != null ? spec.bind("tenant", who.tenantId()) : spec.bindNull("tenant", UUID.class);
        return spec.fetch().rowsUpdated().then();
    }

    private static DatabaseClient.GenericExecuteSpec text(DatabaseClient.GenericExecuteSpec spec, String name, String v) {
        return v == null || v.isBlank() ? spec.bindNull(name, String.class) : spec.bind(name, v.trim());
    }

    private Mono<String> organizationName(SsoIdentity who) {
        if (who.organizationId() == null || !organizations.isEnabled() || who.bearerToken() == null) {
            return Mono.empty();
        }
        return organizations.getOrganization(who.organizationId(), who.bearerToken())
                .map(ExternalOrganizationPort.OrganizationInfo::displayName)
                .onErrorResume(e -> {
                    log.debug("Nom de l'organisation {} indisponible : {}", who.organizationId(), e.getMessage());
                    return Mono.empty();
                });
    }

    /** Entreprise dont la personne est l'administrateur (approuvée ou non). */
    private Mono<CompanyRow> ownCompany(UUID me) {
        if (me == null) {
            return Mono.empty();
        }
        return db.sql("""
                        SELECT c.id, c.name, u.approval_status FROM fleet.companies c
                        JOIN fleet.users u ON u.id = c.id
                        WHERE (u.id = :u OR u.kernel_id = :u) AND u.deleted_at IS NULL
                        LIMIT 1
                        """)
                .bind("u", me)
                .map((row, meta) -> new CompanyRow(row.get("id", UUID.class), row.get("name", String.class),
                        row.get("approval_status", String.class)))
                .one();
    }

    private Mono<CompanyRow> companyByOrganization(UUID org) {
        return db.sql("SELECT id, name FROM fleet.companies WHERE kernel_organization_id = :o")
                .bind("o", org)
                .map((row, meta) -> new CompanyRow(row.get("id", UUID.class), row.get("name", String.class), null))
                .one();
    }

    private Mono<UUID> companyOrganization(UUID companyId) {
        return db.sql("SELECT kernel_organization_id FROM fleet.companies WHERE id = :c")
                .bind("c", companyId)
                .map((row, meta) -> java.util.Optional.ofNullable(row.get("kernel_organization_id", UUID.class)))
                .one()
                .flatMap(Mono::justOrEmpty);
    }

    private static final class CompanyOf {
        UUID id;
        String name;
        UUID organizationId;
    }

    /** Entreprise de la personne (admin, gestionnaire ou chauffeur), pour l'affichage. */
    private Mono<CompanyOf> companyOf(UUID me) {
        return db.sql("""
                        SELECT c.id, c.name, c.kernel_organization_id FROM fleet.companies c
                        WHERE c.id = COALESCE(
                            (SELECT x.id FROM fleet.companies x WHERE x.id = :u),
                            (SELECT fm.created_by_admin_id FROM fleet.fleet_managers fm WHERE fm.user_id = :u),
                            (SELECT f.company_id FROM fleet.drivers d JOIN fleet.fleets f ON f.id = d.fleet_id
                             WHERE d.user_id = :u AND d.deleted_at IS NULL LIMIT 1))
                        """)
                .bind("u", me)
                .map((row, meta) -> {
                    CompanyOf c = new CompanyOf();
                    c.id = row.get("id", UUID.class);
                    c.name = row.get("name", String.class);
                    c.organizationId = row.get("kernel_organization_id", UUID.class);
                    return c;
                })
                .one();
    }
}
