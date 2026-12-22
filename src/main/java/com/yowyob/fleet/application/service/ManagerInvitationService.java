package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.OnboardingException;
import com.yowyob.fleet.domain.model.SsoIdentity;
import com.yowyob.fleet.domain.ports.in.ManageFleetUseCase;
import com.yowyob.fleet.domain.ports.out.ExternalMembershipPort;
import com.yowyob.fleet.domain.ports.out.FleetManagerPersistencePort;
import com.yowyob.fleet.infrastructure.config.KernelTokenHolder;
import io.r2dbc.spi.Readable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Invitation, par l'administrateur, d'une personne Yowyob One ID existante comme gestionnaire de
 * certaines flottes de son entreprise. FleetMan ne crée plus le compte : il
 * <ol>
 *   <li>rattache la personne à l'organisation de l'entreprise côté Kernel
 *       ({@code POST /api/employees/invite?organizationId=}, agence de la première flotte),
 *       avec le jeton de l'admin puis, à défaut, celui du compte propriétaire ;</li>
 *   <li>crée le profil gestionnaire local dès que l'identité Yowyob est connue (réponse du Kernel,
 *       ou identifiant saisi sous forme d'UUID), sinon à la première connexion One ID de la personne
 *       ({@link #claim}, appelé par {@code GET /api/v1/onboarding/status}) ;</li>
 *   <li>lui confie les flottes choisies (transfert contrôlé de {@link ManageFleetUseCase#assignFleetsToManager}).</li>
 * </ol>
 * Un échec Kernel ne bloque pas l'invitation locale (motif dans {@code kernel_sync_error}).
 */
@Slf4j
@Service
public class ManagerInvitationService {

    public record InviteCommand(String identifier, String firstName, String lastName, String phone, List<UUID> fleetIds) {}

    public record Invitation(UUID id, UUID companyId, String identifier, String email, String firstName, String lastName,
                             List<UUID> fleetIds, String status, UUID kernelUserId, String kernelSyncError,
                             UUID acceptedUserId, LocalDateTime acceptedAt, LocalDateTime createdAt) {}

    private static final String SELECT = "SELECT * FROM fleet.manager_invitations";

    private final DatabaseClient db;
    private final CompanyScopeService companyScope;
    private final ExternalMembershipPort membership;
    private final FleetAgencyProvisioner agencies;
    private final KernelTokenHolder ownerToken;
    private final SsoLocalAccounts accounts;
    private final FleetManagerPersistencePort managers;
    private final ManageFleetUseCase fleets;

    public ManagerInvitationService(DatabaseClient db, CompanyScopeService companyScope, ExternalMembershipPort membership,
                                    FleetAgencyProvisioner agencies, KernelTokenHolder ownerToken, SsoLocalAccounts accounts,
                                    FleetManagerPersistencePort managers, @Lazy ManageFleetUseCase fleets) {
        this.db = db;
        this.companyScope = companyScope;
        this.membership = membership;
        this.agencies = agencies;
        this.ownerToken = ownerToken;
        this.accounts = accounts;
        this.managers = managers;
        this.fleets = fleets;
    }

    static boolean isEmail(String s) {
        return s != null && s.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    }

    static UUID asUuid(String s) {
        try {
            return s == null ? null : UUID.fromString(s.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public Mono<Invitation> invite(UUID adminActorId, SsoIdentity caller, InviteCommand cmd) {
        String identifier = cmd.identifier() == null ? "" : cmd.identifier().trim();
        if (identifier.isEmpty()) {
            return Mono.error(OnboardingException.invalid("Indiquez l'adresse e-mail ou l'identifiant Yowyob One ID de la personne."));
        }
        String email = isEmail(identifier) ? identifier.toLowerCase(Locale.ROOT) : null;
        UUID typedUserId = asUuid(identifier);
        List<UUID> fleetIds = cmd.fleetIds() == null ? List.of() : List.copyOf(new LinkedHashSet<>(cmd.fleetIds()));
        return companyScope.requireOwnCompany(adminActorId)
                .flatMap(companyId -> checkFleets(companyId, fleetIds)
                        .then(assertNoPending(companyId, identifier))
                        .then(Mono.defer(() -> insert(companyId, adminActorId, identifier, email, typedUserId, cmd, fleetIds)))
                        .flatMap(id -> attachInKernel(id, companyId, email, cmd, fleetIds, caller)
                                .then(find(id)))
                        .flatMap(inv -> inv.kernelUserId() != null
                                ? accept(inv, new SsoLocalAccounts.Person(inv.kernelUserId(), inv.email(), null,
                                        inv.firstName(), inv.lastName(), cmd.phone(), null)).onErrorResume(e -> {
                                            log.warn("⚠️ Invitation {} gardée en attente : {}", inv.id(), e.getMessage());
                                            return Mono.just(inv);
                                        })
                                : Mono.just(inv)));
    }

    public Flux<Invitation> list(UUID adminActorId) {
        return companyScope.requireOwnCompany(adminActorId)
                .flatMapMany(companyId -> db.sql(SELECT + " WHERE company_id = :c ORDER BY created_at DESC")
                        .bind("c", companyId)
                        .map((row, meta) -> toInvitation(row))
                        .all());
    }

    public Mono<Void> cancel(UUID adminActorId, UUID invitationId) {
        return companyScope.requireOwnCompany(adminActorId)
                .flatMap(companyId -> db.sql("""
                                UPDATE fleet.manager_invitations SET status = 'CANCELLED'
                                WHERE id = :id AND company_id = :c AND status = 'PENDING'
                                """)
                        .bind("id", invitationId).bind("c", companyId)
                        .fetch().rowsUpdated())
                .flatMap(n -> n > 0 ? Mono.<Void>empty() : Mono.error(OnboardingException.invitationNotFound()));
    }

    /**
     * Première connexion One ID d'une personne invitée : invitation en attente retrouvée par son
     * identité Yowyob, son e-mail ou son identifiant, puis acceptée. Vide s'il n'y en a pas.
     */
    public Mono<Invitation> claim(SsoIdentity who) {
        if (who == null || who.kernelUserId() == null) {
            return Mono.empty();
        }
        String email = who.email() == null ? "#none#" : who.email().trim().toLowerCase(Locale.ROOT);
        String username = who.username() == null ? "#none#" : who.username().trim().toLowerCase(Locale.ROOT);
        return db.sql(SELECT + """
                         WHERE status = 'PENDING'
                           AND (kernel_user_id = :u OR LOWER(email) = :email OR LOWER(identifier) IN (:email, :username, :uid))
                         ORDER BY created_at DESC LIMIT 1
                        """)
                .bind("u", who.kernelUserId())
                .bind("email", email)
                .bind("username", username)
                .bind("uid", who.kernelUserId().toString())
                .map((row, meta) -> toInvitation(row))
                .one()
                .flatMap(inv -> accept(inv, new SsoLocalAccounts.Person(who.kernelUserId(),
                        who.email() != null ? who.email() : inv.email(), who.username(), inv.firstName(), inv.lastName(),
                        null, who.tenantId())));
    }

    private Mono<Invitation> accept(Invitation inv, SsoLocalAccounts.Person person) {
        return accounts.ensure(person, "APPROVED")
                .flatMap(user -> assertAvailable(user.getId())
                        .then(companyName(inv.companyId()))
                        .flatMap(name -> managers.createProfile(user.getId(), name, inv.companyId()))
                        .then(db.sql("""
                                        UPDATE fleet.manager_invitations
                                        SET status = 'ACCEPTED', accepted_user_id = :u, accepted_at = :now,
                                            kernel_user_id = COALESCE(kernel_user_id, :k)
                                        WHERE id = :id AND status = 'PENDING'
                                        """)
                                .bind("u", user.getId()).bind("now", LocalDateTime.now())
                                .bind("k", person.kernelUserId()).bind("id", inv.id())
                                .fetch().rowsUpdated())
                        .then(inv.fleetIds().isEmpty() ? Mono.<Void>empty()
                                : fleets.assignFleetsToManager(inv.fleetIds(), user.getId(), inv.companyId())
                                        .onErrorResume(e -> {
                                            log.warn("⚠️ Flottes de l'invitation {} non transférées : {}", inv.id(), e.getMessage());
                                            return Mono.empty();
                                        })))
                .then(find(inv.id()));
    }

    /** La personne ne doit pas être déjà administrateur d'une entreprise ni chauffeur. */
    private Mono<Void> assertAvailable(UUID userId) {
        return db.sql("""
                        SELECT EXISTS (SELECT 1 FROM fleet.companies WHERE id = :u)
                            OR EXISTS (SELECT 1 FROM fleet.drivers WHERE user_id = :u AND deleted_at IS NULL) AS taken
                        """)
                .bind("u", userId)
                .map((row, meta) -> Boolean.TRUE.equals(row.get("taken", Boolean.class)))
                .one()
                .defaultIfEmpty(false)
                .flatMap(taken -> taken ? Mono.<Void>error(OnboardingException.personNotAvailable()) : Mono.<Void>empty());
    }

    private Mono<String> companyName(UUID companyId) {
        return db.sql("SELECT name FROM fleet.companies WHERE id = :c").bind("c", companyId)
                .map((row, meta) -> row.get("name", String.class)).one().defaultIfEmpty("Entreprise");
    }

    private Mono<Void> checkFleets(UUID companyId, List<UUID> fleetIds) {
        if (fleetIds.isEmpty()) {
            return Mono.empty();
        }
        return db.sql("""
                        SELECT COUNT(*) AS n FROM fleet.fleets
                        WHERE id = ANY(:ids) AND company_id = :c AND deleted_at IS NULL
                        """)
                .bind("ids", fleetIds.toArray(new UUID[0])).bind("c", companyId)
                .map((row, meta) -> row.get("n", Long.class))
                .one()
                .flatMap(n -> n != null && n == fleetIds.size() ? Mono.<Void>empty()
                        : Mono.error(OnboardingException.fleetsNotInCompany()));
    }

    private Mono<Void> assertNoPending(UUID companyId, String identifier) {
        return db.sql("""
                        SELECT COUNT(*) AS n FROM fleet.manager_invitations
                        WHERE company_id = :c AND LOWER(identifier) = :i AND status = 'PENDING'
                        """)
                .bind("c", companyId).bind("i", identifier.toLowerCase(Locale.ROOT))
                .map((row, meta) -> row.get("n", Long.class))
                .one()
                .flatMap(n -> n != null && n > 0 ? Mono.<Void>error(OnboardingException.invitationExists()) : Mono.<Void>empty());
    }

    private Mono<UUID> insert(UUID companyId, UUID invitedBy, String identifier, String email, UUID typedUserId,
                              InviteCommand cmd, List<UUID> fleetIds) {
        UUID id = UUID.randomUUID();
        var spec = db.sql("""
                        INSERT INTO fleet.manager_invitations
                            (id, company_id, identifier, email, first_name, last_name, phone, fleet_ids, status,
                             kernel_user_id, invited_by, created_at)
                        VALUES (:id, :c, :identifier, :email, :first, :last, :phone, :fleets, 'PENDING', :k, :by, :now)
                        """)
                .bind("id", id).bind("c", companyId).bind("identifier", identifier)
                .bind("fleets", fleetIds.toArray(new UUID[0])).bind("by", invitedBy).bind("now", LocalDateTime.now());
        spec = email != null ? spec.bind("email", email) : spec.bindNull("email", String.class);
        spec = bindText(spec, "first", cmd.firstName());
        spec = bindText(spec, "last", cmd.lastName());
        spec = bindText(spec, "phone", cmd.phone());
        spec = typedUserId != null ? spec.bind("k", typedUserId) : spec.bindNull("k", UUID.class);
        return spec.fetch().rowsUpdated().thenReturn(id);
    }

    private static DatabaseClient.GenericExecuteSpec bindText(DatabaseClient.GenericExecuteSpec spec, String name, String value) {
        return value == null || value.isBlank() ? spec.bindNull(name, String.class) : spec.bind(name, value.trim());
    }

    /** Rattachement Kernel (meilleur effort) : fiche d'employé dans l'organisation, agence de la première flotte. */
    private Mono<Void> attachInKernel(UUID invitationId, UUID companyId, String email, InviteCommand cmd,
                                      List<UUID> fleetIds, SsoIdentity caller) {
        if (!membership.isEnabled() || email == null) {
            return Mono.empty();
        }
        return agencies.companyOrganization(companyId)
                .flatMap(org -> firstAgency(fleetIds)
                        .map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                        .flatMap(agency -> {
                            var command = new ExternalMembershipPort.InviteCommand(email, cmd.firstName(), cmd.lastName(),
                                    cmd.phone(), agency.orElse(null), "Gestionnaire de flotte");
                            Mono<ExternalMembershipPort.Membership> withOwner = Mono.defer(() -> ownerToken.getValidAccessToken()
                                    .flatMap(t -> membership.inviteEmployee(org, command, t)));
                            Mono<ExternalMembershipPort.Membership> call = caller != null && caller.bearerToken() != null
                                    ? membership.inviteEmployee(org, command, caller.bearerToken())
                                            .onErrorResume(e -> withOwner)
                                    : withOwner;
                            return call;
                        }))
                .flatMap(m -> {
                    var spec = db.sql("""
                                    UPDATE fleet.manager_invitations
                                    SET kernel_user_id = COALESCE(:k, kernel_user_id), kernel_membership_id = :m,
                                        kernel_sync_error = NULL
                                    WHERE id = :id
                                    """)
                            .bind("id", invitationId);
                    spec = m.userId() != null ? spec.bind("k", m.userId()) : spec.bindNull("k", UUID.class);
                    spec = m.id() != null ? spec.bind("m", m.id()) : spec.bindNull("m", UUID.class);
                    return spec.fetch().rowsUpdated().then();
                })
                .onErrorResume(e -> {
                    String why = e.getMessage() == null ? "Erreur Kernel" : e.getMessage();
                    log.warn("⚠️ Rattachement Kernel de l'invitation {} échoué : {}", invitationId, why);
                    return db.sql("UPDATE fleet.manager_invitations SET kernel_sync_error = :e WHERE id = :id")
                            .bind("e", why.length() > 500 ? why.substring(0, 500) : why).bind("id", invitationId)
                            .fetch().rowsUpdated().then();
                });
    }

    private Mono<UUID> firstAgency(List<UUID> fleetIds) {
        if (fleetIds.isEmpty()) {
            return Mono.empty();
        }
        return db.sql("SELECT kernel_agency_id FROM fleet.fleets WHERE id = :f")
                .bind("f", fleetIds.get(0))
                .map((row, meta) -> java.util.Optional.ofNullable(row.get("kernel_agency_id", UUID.class)))
                .one()
                .flatMap(Mono::justOrEmpty);
    }

    private Mono<Invitation> find(UUID id) {
        return db.sql(SELECT + " WHERE id = :id").bind("id", id)
                .map((row, meta) -> toInvitation(row))
                .one()
                .switchIfEmpty(Mono.error(OnboardingException.invitationNotFound()));
    }

    static Invitation toInvitation(Readable row) {
        Object raw = row.get("fleet_ids");
        List<UUID> fleetIds = raw instanceof UUID[] arr ? Arrays.asList(arr)
                : raw instanceof List<?> l ? l.stream().map(o -> (UUID) o).toList() : List.of();
        return new Invitation(row.get("id", UUID.class), row.get("company_id", UUID.class),
                row.get("identifier", String.class), row.get("email", String.class),
                row.get("first_name", String.class), row.get("last_name", String.class), fleetIds,
                row.get("status", String.class), row.get("kernel_user_id", UUID.class),
                row.get("kernel_sync_error", String.class), row.get("accepted_user_id", UUID.class),
                row.get("accepted_at", LocalDateTime.class), row.get("created_at", LocalDateTime.class));
    }
}
