package com.yowyob.fleet.infrastructure.config;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * Maintient en mémoire un token Kernel valide pour le compte owner (bootstrap admin).
 * Utilise {@link KernelAuthApiClient} directement pour éviter la dépendance circulaire avec {@code AuthPort}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KernelTokenHolder {

    private final KernelAuthApiClient kernelClient;
    private final ObjectMapper objectMapper = JsonMapper.builderWithJackson2Defaults().build();

    // Identifiant de connexion Kernel (identité Yowyob) ; l'email personnel n'est
    // plus accepté au login. Repli sur l'email pour les configurations anciennes.
    @Value("${application.bootstrap.admin.principal:${application.bootstrap.admin.email:joeltaba4@gmail.com}}")
    private String username;

    @Value("${application.bootstrap.admin.password:}")
    private String password;

    @Value("${application.kernel.organization-id:}")
    private String defaultOrgId;

    @Value("${application.kernel.service:FLEET_MANAGEMENT}")
    private String serviceName;

    private static final long REFRESH_MARGIN_SECONDS = 60L;

    private volatile HeldToken currentToken = null;

    public record HeldToken(String accessToken, Instant expiresAt) {
        public boolean isStillValid() {
            return Instant.now().isBefore(expiresAt.minusSeconds(REFRESH_MARGIN_SECONDS));
        }
    }

    public Mono<String> getValidAccessToken() {
        HeldToken held = currentToken;
        if (held != null && held.isStillValid()) {
            log.debug("🔑 [KERNEL TOKEN] Token en cache encore valide jusqu'à {}", held.expiresAt());
            return Mono.just(held.accessToken());
        }
        log.info("🔄 [KERNEL TOKEN] Token absent ou expiré : nouveau login en cours...");
        return doLogin();
    }

    private Mono<String> doLogin() {
        if (password == null || password.isBlank()) {
            // Pas de mot de passe propriétaire configuré : on ne tente rien (évite des échecs
            // répétés qui pourraient bloquer le compte côté Kernel).
            return Mono.error(new IllegalStateException(
                    "Compte propriétaire Kernel non configuré (KERNEL_OWNER_PASSWORD vide)"));
        }
        return kernelClient.discoverContexts(new KernelAuthApiClient.LoginRequest(username, password))
                .flatMap(discoverResp -> {
                    if (!discoverResp.success() || discoverResp.data() == null
                            || discoverResp.data().contexts() == null
                            || discoverResp.data().contexts().isEmpty()) {
                        return Mono.error(new IllegalStateException("discover-contexts échoué pour owner"));
                    }
                    ContextSelection selection = resolveContextAndOrganization(discoverResp.data().contexts());
                    return kernelClient.selectContext(new KernelAuthApiClient.SelectContextRequest(
                            discoverResp.data().selectionToken(),
                            selection.contextId(),
                            selection.organizationId()
                    ));
                })
                .map(selectResp -> {
                    if (!selectResp.success() || selectResp.data() == null
                            || selectResp.data().session() == null) {
                        throw new IllegalStateException("select-context échoué pour owner");
                    }
                    return selectResp.data().session().accessToken();
                })
                .flatMap(token -> {
                    Instant expiresAt = extractExpFromJwt(token);
                    currentToken = new HeldToken(token, expiresAt);
                    log.info("✅ [KERNEL TOKEN] Nouveau token owner, expire à {}", expiresAt);
                    return Mono.just(token);
                })
                .onErrorResume(e -> {
                    log.error("❌ [KERNEL TOKEN] Login owner impossible : {}", e.getMessage());
                    return Mono.error(e);
                });
    }

    private UUID resolveDefaultOrgId() {
        if (defaultOrgId == null || defaultOrgId.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(defaultOrgId);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private ContextSelection resolveContextAndOrganization(List<KernelAuthApiClient.DiscoveredContext> contexts) {
        UUID configuredOrgId = resolveDefaultOrgId();

        KernelAuthApiClient.DiscoveredContext contextForConfiguredOrg = null;
        if (configuredOrgId != null) {
            contextForConfiguredOrg = contexts.stream()
                    .filter(c -> c.organizations() != null && c.organizations().stream()
                            .anyMatch(o -> configuredOrgId.equals(o.organizationId())))
                    .findFirst()
                    .orElse(null);
        }

        KernelAuthApiClient.DiscoveredContext selectedContext = contextForConfiguredOrg;
        if (selectedContext == null) {
            selectedContext = contexts.stream()
                    .filter(c -> c.organizations() != null && c.organizations().stream()
                            .anyMatch(o -> o.providesService(serviceName)))
                    .findFirst()
                    .orElse(contexts.get(0));
        }

        UUID selectedOrgId = null;
        if (selectedContext.organizations() != null && !selectedContext.organizations().isEmpty()) {
            if (configuredOrgId != null && selectedContext.organizations().stream()
                    .anyMatch(o -> configuredOrgId.equals(o.organizationId()))) {
                selectedOrgId = configuredOrgId;
            } else {
                selectedOrgId = selectedContext.organizations().stream()
                        .filter(o -> o.providesService(serviceName))
                        .map(KernelAuthApiClient.OrganizationRef::organizationId)
                        .findFirst()
                        .orElse(selectedContext.organizations().get(0).organizationId());
            }
        } else if (configuredOrgId != null) {
            selectedOrgId = configuredOrgId;
        }

        return new ContextSelection(selectedContext.contextId(), selectedOrgId);
    }

    private record ContextSelection(String contextId, UUID organizationId) {}

    private Instant extractExpFromJwt(String token) {
        try {
            String rawToken = token.startsWith("Bearer ") ? token.substring(7) : token;
            String[] parts = rawToken.split("\\.");
            if (parts.length < 2) return Instant.now().plusSeconds(900);

            String payloadJson = new String(
                    Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            JsonNode payload = objectMapper.readTree(payloadJson);

            long exp = payload.has("exp") ? payload.get("exp").asLong(0) : 0;
            return exp > 0 ? Instant.ofEpochSecond(exp) : Instant.now().plusSeconds(900);
        } catch (Exception e) {
            log.warn("⚠️ [KERNEL TOKEN] JWT exp illisible, fallback 15min");
            return Instant.now().plusSeconds(900);
        }
    }

    public Instant getCurrentTokenExpiry() {
        HeldToken held = currentToken;
        return held != null ? held.expiresAt() : null;
    }

    public Mono<String> forceRefresh() {
        log.info("🔄 [KERNEL TOKEN] Renouvellement forcé demandé.");
        currentToken = null;
        return doLogin();
    }
}
