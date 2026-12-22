package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.exception.AuthException;
import com.yowyob.fleet.domain.exception.SsoException;
import com.yowyob.fleet.domain.ports.out.SsoKernelPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

/**
 * Appels SSO au noyau, d'après le contrat Yowyob One ID et sdk/yowauth-sso.ts.
 *
 * - {@code rootClient} : racine du noyau, POST /oauth2/token (client_secret_post, formulaire) ;
 * - {@code apiClient} : base de nos clients Kernel (…/kernel-api), routes /api/auth/*, avec
 *   Authorization (jeton de l'utilisateur), X-Client-Id et X-Api-Key.
 *
 * Aucun jeton, code ni clé n'est écrit dans les journaux.
 */
@Slf4j
public class KernelSsoAdapter implements SsoKernelPort {

    private static final ObjectMapper MAPPER = JsonMapper.builderWithJackson2Defaults().build();

    private final WebClient rootClient;
    private final WebClient apiClient;
    private final String clientId;
    private final String clientSecret;

    public KernelSsoAdapter(WebClient rootClient, WebClient apiClient, String clientId, String clientSecret) {
        this.rootClient = rootClient;
        this.apiClient = apiClient;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    private record Reply(int status, JsonNode body) {}

    // ── Échange du code ─────────────────────────────────────────────────────

    @Override
    public Mono<SsoTokens> exchangeCode(String code, String redirectUri, String codeVerifier) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "authorization_code");
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
        form.add("code", code);
        form.add("redirect_uri", redirectUri);
        form.add("code_verifier", codeVerifier);

        return rootClient.post()
                .uri("/oauth2/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(form))
                .exchangeToMono(this::read)
                .onErrorMap(KernelSsoAdapter::isConnectivity, e -> SsoException.unavailable())
                .flatMap(reply -> {
                    if (reply.status() >= 200 && reply.status() < 300) {
                        JsonNode b = reply.body();
                        String accessToken = text(b, "access_token");
                        if (accessToken == null) {
                            log.error("❌ [SSO] Réponse /oauth2/token sans access_token");
                            return Mono.error(SsoException.ssoError(null, HttpStatus.BAD_REQUEST));
                        }
                        return Mono.just(new SsoTokens(
                                accessToken,
                                b.path("expires_in").asLong(0),
                                text(b, "refresh_token"),
                                b.hasNonNull("refresh_expires_in") ? b.get("refresh_expires_in").asLong() : null,
                                text(b, "tenant_id"),
                                text(b, "organization_id"),
                                text(b, "agency_id"),
                                text(b, "user_id")));
                    }
                    String error = text(reply.body(), "error");
                    log.warn("⚠️ [SSO] Échange du code refusé : HTTP {} error={}", reply.status(), error);
                    if ("invalid_grant".equals(error)) {
                        return Mono.error(SsoException.invalidGrant());
                    }
                    if ("invalid_client".equals(error) || reply.status() == 401) {
                        log.error("❌ [SSO] invalid_client : vérifier KERNEL_CLIENT_ID / KERNEL_API_KEY");
                    }
                    return Mono.error(SsoException.ssoError(null, HttpStatus.BAD_REQUEST));
                });
    }

    // ── Déconnexion ─────────────────────────────────────────────────────────

    @Override
    public Mono<Void> logout(String accessToken, String refreshToken) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (refreshToken != null && !refreshToken.isBlank()) body.put("refreshToken", refreshToken);
        return apiClient.post()
                .uri("/api/auth/logout")
                .headers(h -> userHeaders(h, accessToken))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchangeToMono(this::read)
                .flatMap(reply -> {
                    if (reply.status() >= 400) {
                        log.warn("⚠️ [SSO] Révocation au noyau : HTTP {}", reply.status());
                    }
                    return Mono.<Void>empty();
                });
    }

    // ── Contextes de travail ────────────────────────────────────────────────

    @Override
    @SuppressWarnings("unchecked")
    public Mono<Map<String, Object>> listContexts(String accessToken) {
        return apiClient.get()
                .uri("/api/auth/me/contexts")
                .headers(h -> userHeaders(h, accessToken))
                .exchangeToMono(this::read)
                .onErrorMap(KernelSsoAdapter::isConnectivity, e -> SsoException.unavailable())
                .flatMap(reply -> {
                    if (reply.status() >= 200 && reply.status() < 300) {
                        JsonNode data = reply.body().has("data") ? reply.body().get("data") : reply.body();
                        if (data == null || !data.isObject()) {
                            return Mono.just(Map.<String, Object>of("contexts", java.util.List.of()));
                        }
                        return Mono.just((Map<String, Object>) MAPPER.convertValue(data, Map.class));
                    }
                    return Mono.error(contextError(reply));
                });
    }

    @Override
    public Mono<SwitchResult> switchContext(String accessToken, UUID tenantId, UUID organizationId, UUID agencyId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tenantId", tenantId);
        body.put("organizationId", organizationId);
        body.put("agencyId", agencyId);
        return apiClient.post()
                .uri("/api/auth/switch-context")
                .headers(h -> userHeaders(h, accessToken))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchangeToMono(this::read)
                .onErrorMap(KernelSsoAdapter::isConnectivity, e -> SsoException.unavailable())
                .flatMap(reply -> {
                    if (reply.status() < 200 || reply.status() >= 300) {
                        return Mono.error(contextError(reply));
                    }
                    JsonNode data = reply.body().path("data");
                    if ("CONFIRM_MFA".equals(text(data, "nextStep"))) {
                        return Mono.just(new SwitchResult(true, null));
                    }
                    JsonNode session = data.path("session");
                    String newAccess = text(session, "accessToken");
                    if (newAccess == null) {
                        log.error("❌ [SSO] switch-context sans session ni étape MFA");
                        return Mono.error(SsoException.ssoError("Changement impossible.", HttpStatus.BAD_GATEWAY));
                    }
                    return Mono.just(new SwitchResult(false, new SsoTokens(
                            newAccess,
                            session.path("expiresInSeconds").asLong(0),
                            text(session, "refreshToken"),
                            session.hasNonNull("refreshExpiresInSeconds")
                                    ? session.get("refreshExpiresInSeconds").asLong() : null,
                            text(data, "selectedTenantId"),
                            text(data, "selectedOrganizationId"),
                            text(data, "selectedAgencyId"),
                            null)));
                });
    }

    // ── Outils ──────────────────────────────────────────────────────────────

    private RuntimeException contextError(Reply reply) {
        String kernelCode = text(reply.body(), "errorCode");
        String message = text(reply.body(), "message");
        log.warn("⚠️ [SSO] Contexte refusé par le noyau : HTTP {} errorCode={}", reply.status(), kernelCode);
        return switch (reply.status()) {
            case 401 -> AuthException.tokenExpired();
            case 403 -> new SsoException(
                    kernelCode != null && kernelCode.toUpperCase().contains("AGENCY")
                            ? SsoException.AGENCY_NOT_AVAILABLE
                            : SsoException.CONTEXT_NOT_AVAILABLE,
                    message != null ? message : "Organisation ou agence non accessible.",
                    HttpStatus.FORBIDDEN);
            case 404 -> SsoException.switchUnsupported();
            default -> SsoException.ssoError("Changement impossible.",
                    reply.status() >= 500 ? HttpStatus.BAD_GATEWAY : HttpStatus.BAD_REQUEST);
        };
    }

    private void userHeaders(HttpHeaders headers, String accessToken) {
        String token = accessToken == null ? "" : accessToken.trim();
        headers.set(HttpHeaders.AUTHORIZATION, token.startsWith("Bearer ") ? token : "Bearer " + token);
        headers.set("X-Client-Id", clientId);
        headers.set("X-Api-Key", clientSecret);
    }

    private Mono<Reply> read(org.springframework.web.reactive.function.client.ClientResponse response) {
        int status = response.statusCode().value();
        return response.bodyToMono(String.class)
                .defaultIfEmpty("")
                .map(raw -> new Reply(status, parse(raw)));
    }

    private static JsonNode parse(String raw) {
        try {
            JsonNode node = raw == null || raw.isBlank() ? null : MAPPER.readTree(raw);
            return node != null ? node : MAPPER.createObjectNode();
        } catch (Exception e) {
            return MAPPER.createObjectNode();
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null) return null;
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isValueNode()) return null;
        String text = value.asString();
        return text == null || text.isBlank() ? null : text;
    }

    private static boolean isConnectivity(Throwable e) {
        Throwable current = e;
        while (current != null) {
            if (current instanceof WebClientRequestException
                    || current instanceof java.net.ConnectException
                    || current instanceof java.net.UnknownHostException
                    || current instanceof TimeoutException
                    || current instanceof io.netty.handler.timeout.ReadTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
