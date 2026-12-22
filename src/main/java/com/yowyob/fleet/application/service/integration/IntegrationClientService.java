package com.yowyob.fleet.application.service.integration;

import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.CompanyScopeService;
import com.yowyob.fleet.domain.exception.IntegrationException;
import com.yowyob.fleet.domain.model.IntegrationScope;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Applications clientes de l'API d'intégration.
 *
 * <p>Le super administrateur crée une application (nom, système, droits) ; elle reçoit un identifiant
 * et un secret, montré une seule fois. Chaque entreprise décide ensuite si cette application peut
 * utiliser ses flottes (l'administrateur de l'entreprise accorde ou retire l'accès ; le super
 * administrateur peut aussi le faire à la création).
 */
@Service
@RequiredArgsConstructor
public class IntegrationClientService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final DatabaseClient db;
    private final AccessScopeService accessScope;
    private final CompanyScopeService companyScope;

    public record CompanyRef(UUID id, String name) {}

    public record ClientView(UUID id, String clientId, String name, String systemName, String description,
                             List<String> scopes, boolean active, LocalDateTime createdAt, LocalDateTime revokedAt,
                             LocalDateTime lastUsedAt, List<CompanyRef> companies) {}

    /** Réponse de création ou de renouvellement : le secret n'est jamais relisible ensuite. */
    public record IssuedCredentials(ClientView client, String clientSecret) {}

    /** Application authentifiée par son identifiant et son secret. */
    public record AuthenticatedClient(UUID id, String clientId, Set<String> scopes) {}

    /** Vue d'une application pour l'administrateur d'une entreprise. */
    public record CompanyClientView(UUID id, String clientId, String name, String systemName, String description,
                                    List<String> scopes, boolean authorized, LocalDateTime authorizedAt) {}

    public record CreateCommand(String name, String systemName, String description, Collection<String> scopes,
                                Collection<UUID> companyIds) {}

    private record Row(UUID id, String clientId, String name, String systemName, String description, String scopes,
                       boolean active, LocalDateTime createdAt, LocalDateTime revokedAt, LocalDateTime lastUsedAt) {}

    private static final String SELECT = """
            SELECT id, client_id, name, system_name, description, scopes, active, created_at, revoked_at, last_used_at
            FROM fleet.integration_clients
            """;

    // ── Super administrateur ────────────────────────────────────────────────

    @Transactional
    public Mono<IssuedCredentials> create(UUID actorId, CreateCommand cmd) {
        return Mono.defer(() -> doCreate(actorId, cmd));
    }

    private Mono<IssuedCredentials> doCreate(UUID actorId, CreateCommand cmd) {
        String name = trimmed(cmd.name(), "name", 150);
        String system = trimmed(cmd.systemName(), "systemName", 80);
        if (!system.matches("[a-z0-9][a-z0-9._-]*")) {
            return Mono.error(IntegrationException.invalidInput(
                    "systemName : minuscules, chiffres, « . », « _ » ou « - » uniquement (ex. my-logistics-app)."));
        }
        Set<String> scopes = validScopes(cmd.scopes());
        String description = cmd.description() == null || cmd.description().isBlank() ? null : cmd.description().trim();
        if (description != null && description.length() > 500) {
            return Mono.error(IntegrationException.invalidInput("description : 500 caractères au plus."));
        }
        UUID id = UUID.randomUUID();
        String clientId = "fmc_" + HexFormat.of().formatHex(randomBytes(10));
        String secret = newSecret();
        return accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId)
                .flatMap(actor -> db.sql("""
                                INSERT INTO fleet.integration_clients
                                    (id, client_id, secret_hash, name, system_name, description, scopes, created_by)
                                VALUES (:id, :cid, :hash, :name, :system, :description, :scopes, :actor)
                                """)
                        .bind("id", id).bind("cid", clientId).bind("hash", hash(secret))
                        .bind("name", name).bind("system", system)
                        .bind("description", org.springframework.r2dbc.core.Parameter.fromOrEmpty(description, String.class))
                        .bind("scopes", String.join(" ", scopes)).bind("actor", actor)
                        .then()
                        .then(grantAll(id, cmd.companyIds(), actor)))
                .then(Mono.defer(() -> get(id)))
                .map(view -> new IssuedCredentials(view, secret));
    }

    public Flux<ClientView> list() {
        return db.sql(SELECT + " ORDER BY created_at DESC").map(IntegrationClientService::row).all()
                .concatMap(this::withCompanies);
    }

    public Mono<ClientView> get(UUID id) {
        return findRow(id).flatMap(this::withCompanies);
    }

    public Mono<ClientView> revoke(UUID id, UUID actorId) {
        return accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId)
                .flatMap(actor -> db.sql("""
                                UPDATE fleet.integration_clients SET active = FALSE, revoked_at = now(), revoked_by = :actor
                                WHERE id = :id AND active
                                """)
                        .bind("id", id).bind("actor", actor).fetch().rowsUpdated())
                .then(get(id))
                .switchIfEmpty(Mono.error(IntegrationException.clientNotFound()));
    }

    /** Nouveau secret : l'ancien cesse aussitôt de fonctionner (les jetons déjà émis expirent normalement). */
    public Mono<IssuedCredentials> rotateSecret(UUID id) {
        String secret = newSecret();
        return db.sql("UPDATE fleet.integration_clients SET secret_hash = :hash, secret_rotated_at = now() WHERE id = :id AND active")
                .bind("hash", hash(secret)).bind("id", id).fetch().rowsUpdated()
                .flatMap(n -> n == 0 ? Mono.error(IntegrationException.clientNotFound()) : get(id))
                .map(view -> new IssuedCredentials(view, secret));
    }

    @Transactional
    public Mono<ClientView> setCompanies(UUID id, Collection<UUID> companyIds, UUID actorId) {
        return findRow(id).switchIfEmpty(Mono.error(IntegrationException.clientNotFound()))
                .flatMap(row -> accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId))
                .flatMap(actor -> db.sql("DELETE FROM fleet.integration_client_companies WHERE client_id = :id")
                        .bind("id", id).then()
                        .then(grantAll(id, companyIds, actor)))
                .then(Mono.defer(() -> get(id)));
    }

    // ── Administrateur d'entreprise ─────────────────────────────────────────

    /** Applications actives, avec l'état d'autorisation pour l'entreprise de l'administrateur. */
    public Flux<CompanyClientView> listForCompany(UUID actorId) {
        return adminCompany(actorId).flatMapMany(companyId -> db.sql("""
                        SELECT c.id, c.client_id, c.name, c.system_name, c.description, c.scopes, cc.granted_at
                        FROM fleet.integration_clients c
                        LEFT JOIN fleet.integration_client_companies cc ON cc.client_id = c.id AND cc.company_id = :company
                        WHERE c.active
                        ORDER BY c.name
                        """)
                .bind("company", companyId)
                .map((r, m) -> {
                    LocalDateTime grantedAt = r.get("granted_at", LocalDateTime.class);
                    return new CompanyClientView(r.get("id", UUID.class), r.get("client_id", String.class),
                            r.get("name", String.class), r.get("system_name", String.class),
                            r.get("description", String.class), splitScopes(r.get("scopes", String.class)),
                            grantedAt != null, grantedAt);
                })
                .all());
    }

    public Mono<Void> authorizeForCompany(UUID actorId, UUID clientUuid) {
        return adminCompany(actorId).flatMap(companyId -> activeRow(clientUuid)
                .flatMap(row -> accessScope.resolveLocalUserId(actorId).defaultIfEmpty(actorId))
                .flatMap(actor -> grant(clientUuid, companyId, actor)));
    }

    public Mono<Void> withdrawForCompany(UUID actorId, UUID clientUuid) {
        return adminCompany(actorId).flatMap(companyId -> db.sql(
                        "DELETE FROM fleet.integration_client_companies WHERE client_id = :id AND company_id = :company")
                .bind("id", clientUuid).bind("company", companyId).then());
    }

    // ── Authentification des applications ──────────────────────────────────

    /** Identifiant et secret valides d'une application active ; vide sinon. */
    public Mono<AuthenticatedClient> authenticate(String clientId, String secret) {
        if (clientId == null || secret == null || clientId.isBlank() || secret.isBlank()) {
            return Mono.empty();
        }
        return db.sql("SELECT id, client_id, secret_hash, scopes FROM fleet.integration_clients WHERE client_id = :cid AND active")
                .bind("cid", clientId.trim())
                .map((r, m) -> new Object[]{r.get("id", UUID.class), r.get("client_id", String.class),
                        r.get("secret_hash", String.class), r.get("scopes", String.class)})
                .one()
                .filter(r -> MessageDigest.isEqual(hash(secret).getBytes(StandardCharsets.US_ASCII),
                        ((String) r[2]).getBytes(StandardCharsets.US_ASCII)))
                .flatMap(r -> db.sql("UPDATE fleet.integration_clients SET last_used_at = now() WHERE id = :id")
                        .bind("id", r[0]).then()
                        .thenReturn(new AuthenticatedClient((UUID) r[0], (String) r[1],
                                new LinkedHashSet<>(splitScopes((String) r[3])))));
    }

    /** Application active et entreprises qui l'autorisent, relues à chaque requête. */
    public Mono<ActiveClient> loadActive(UUID clientUuid) {
        return activeRow(clientUuid).flatMap(row -> companyIds(clientUuid)
                .map(companies -> new ActiveClient(row.id(), row.clientId(), row.name(), row.systemName(),
                        new LinkedHashSet<>(splitScopes(row.scopes())), companies)));
    }

    public record ActiveClient(UUID id, String clientId, String name, String systemName, Set<String> scopes,
                               Set<UUID> companyIds) {}

    // ── Outils ──────────────────────────────────────────────────────────────

    private Mono<UUID> adminCompany(UUID actorId) {
        return companyScope.isCompanyAdmin(actorId)
                .flatMap(admin -> admin ? companyScope.resolveCompanyId(actorId) : Mono.<UUID>empty())
                .switchIfEmpty(Mono.error(IntegrationException.companyRequired()));
    }

    private Mono<Row> findRow(UUID id) {
        return db.sql(SELECT + " WHERE id = :id").bind("id", id).map(IntegrationClientService::row).one();
    }

    private Mono<Row> activeRow(UUID id) {
        return findRow(id).filter(Row::active).switchIfEmpty(Mono.error(IntegrationException.clientNotFound()));
    }

    private Mono<Set<UUID>> companyIds(UUID clientUuid) {
        return db.sql("SELECT company_id FROM fleet.integration_client_companies WHERE client_id = :id")
                .bind("id", clientUuid).map((r, m) -> r.get("company_id", UUID.class)).all()
                .collect(Collectors.toUnmodifiableSet());
    }

    private Mono<ClientView> withCompanies(Row row) {
        return db.sql("""
                        SELECT co.id, co.name FROM fleet.integration_client_companies cc
                        JOIN fleet.companies co ON co.id = cc.company_id
                        WHERE cc.client_id = :id ORDER BY co.name
                        """)
                .bind("id", row.id()).map((r, m) -> new CompanyRef(r.get("id", UUID.class), r.get("name", String.class)))
                .all().collectList()
                .map(companies -> new ClientView(row.id(), row.clientId(), row.name(), row.systemName(), row.description(),
                        splitScopes(row.scopes()), row.active(), row.createdAt(), row.revokedAt(), row.lastUsedAt(),
                        companies));
    }

    private Mono<Void> grantAll(UUID clientUuid, Collection<UUID> companyIds, UUID actor) {
        if (companyIds == null || companyIds.isEmpty()) return Mono.empty();
        return Flux.fromIterable(new LinkedHashSet<>(companyIds))
                .concatMap(companyId -> db.sql("SELECT EXISTS (SELECT 1 FROM fleet.companies WHERE id = :c) AS ok")
                        .bind("c", companyId).map((r, m) -> Boolean.TRUE.equals(r.get("ok", Boolean.class))).one()
                        .flatMap(ok -> ok ? grant(clientUuid, companyId, actor)
                                : Mono.error(IntegrationException.invalidInput("Entreprise inconnue : " + companyId + "."))))
                .then();
    }

    private Mono<Void> grant(UUID clientUuid, UUID companyId, UUID actor) {
        return db.sql("""
                        INSERT INTO fleet.integration_client_companies (client_id, company_id, granted_by)
                        VALUES (:id, :company, :actor) ON CONFLICT (client_id, company_id) DO NOTHING
                        """)
                .bind("id", clientUuid).bind("company", companyId).bind("actor", actor).then();
    }

    private static Row row(io.r2dbc.spi.Readable r) {
        return new Row(r.get("id", UUID.class), r.get("client_id", String.class), r.get("name", String.class),
                r.get("system_name", String.class), r.get("description", String.class), r.get("scopes", String.class),
                Boolean.TRUE.equals(r.get("active", Boolean.class)), r.get("created_at", LocalDateTime.class),
                r.get("revoked_at", LocalDateTime.class), r.get("last_used_at", LocalDateTime.class));
    }

    static Set<String> validScopes(Collection<String> requested) {
        if (requested == null || requested.isEmpty()) {
            throw IntegrationException.invalidInput("scopes : au moins un droit est requis.");
        }
        Set<String> scopes = new LinkedHashSet<>();
        for (String s : requested) {
            String value = s == null ? "" : s.trim();
            scopes.add(IntegrationScope.of(value).orElseThrow(() -> IntegrationException.unknownScope(value)).value());
        }
        return scopes;
    }

    static List<String> splitScopes(String scopes) {
        List<String> list = new ArrayList<>();
        if (scopes != null) {
            for (String s : scopes.split(" ")) if (!s.isBlank()) list.add(s);
        }
        return list;
    }

    private static String trimmed(String value, String field, int max) {
        if (value == null || value.isBlank()) {
            throw IntegrationException.invalidInput(field + " : obligatoire.");
        }
        String v = value.trim();
        if (v.length() > max) {
            throw IntegrationException.invalidInput(field + " : " + max + " caractères au plus.");
        }
        return v;
    }

    private static String newSecret() {
        return "fms_" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32));
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    static String hash(String secret) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
