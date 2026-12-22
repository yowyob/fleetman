package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.SsoException;
import com.yowyob.fleet.domain.ports.in.AuthUseCase;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.domain.ports.out.SsoKernelPort;
import com.yowyob.fleet.domain.ports.out.SsoPendingStorePort;
import com.yowyob.fleet.infrastructure.config.SsoProperties;
import com.yowyob.fleet.infrastructure.config.security.JwtClaims;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;

/**
 * Connexion par Yowyob One ID : FleetMan (ce backend) est le BFF du contrat SSO. Il garde la clé du
 * client et le vérificateur PKCE, le navigateur ne voit que le state (cookie HttpOnly) et le code.
 *
 * Parcours : {@link #start} (state + PKCE, 302 vers le portail) → retour du portail sur la page
 * /auth/callback du front → {@link #exchange} (state vérifié, code échangé, session FleetMan ouverte
 * comme après POST /api/v1/auth/login).
 */
@Slf4j
@Service
public class SsoService {

    public static final Set<String> ALLOWED_PROMPTS = Set.of("login", "create", "select_account");
    public static final String START_PATH = "/api/v1/auth/sso/start";

    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private final SecureRandom random = new SecureRandom();

    private final SsoProperties properties;
    private final SsoKernelPort kernel;
    private final SsoPendingStorePort pendingStore;
    private final AuthUseCase authUseCase;
    private final String clientId;
    private final String clientSecret;

    public SsoService(
            SsoProperties properties,
            SsoKernelPort kernel,
            SsoPendingStorePort pendingStore,
            AuthUseCase authUseCase,
            @Value("${application.kernel.client-id:}") String clientId,
            @Value("${application.kernel.api-key:}") String clientSecret) {
        this.properties = properties;
        this.kernel = kernel;
        this.pendingStore = pendingStore;
        this.authUseCase = authUseCase;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
    }

    /** Redirection de départ ; {@code state} null quand le SSO n'est pas disponible (pas de cookie). */
    public record StartResult(String redirectUrl, String state) {}

    /** Session ouverte : la réponse de login FleetMan et le contexte choisi sur le portail. */
    public record SsoSession(AuthPort.AuthResponse auth, String tenantId, String organizationId, String agencyId) {}

    /** Résultat d'un changement de contexte : session, ou passage par le portail (MFA). */
    public record SwitchOutcome(SsoSession session, boolean mfaRequired, String ssoUrl) {}

    public boolean isConfigured() {
        return properties.isEnabled()
                && notBlank(properties.getPortalUrl())
                && notBlank(properties.getRedirectUri())
                && notBlank(properties.getKernelBaseUrl())
                && notBlank(clientId)
                && notBlank(clientSecret);
    }

    public String portalUrl() {
        return trimSlash(properties.getPortalUrl());
    }

    // ── Départ ──────────────────────────────────────────────────────────────

    public Mono<StartResult> start(String prompt, String organizationId, String agencyId) {
        if (!isConfigured()) {
            return Mono.just(new StartResult(properties.frontUrlOrDefault() + "/login?erreur=sso-indisponible", null));
        }
        String verifier = randomUrlSafe(32);
        String state = randomUrlSafe(24);
        String challenge = B64URL.encodeToString(sha256(verifier.getBytes(StandardCharsets.US_ASCII)));

        Map<String, String> params = new LinkedHashMap<>();
        params.put("response_type", "code");
        params.put("client_id", clientId);
        params.put("redirect_uri", properties.getRedirectUri());
        params.put("state", state);
        params.put("code_challenge", challenge);
        params.put("code_challenge_method", "S256");
        params.put("scope", "openid");
        if (prompt != null && ALLOWED_PROMPTS.contains(prompt)) params.put("prompt", prompt);
        UUID org = parseUuid(organizationId);
        if (org != null) params.put("organization_id", org.toString());
        UUID agency = parseUuid(agencyId);
        if (agency != null) params.put("agency_id", agency.toString());

        String url = portalUrl() + "/authorize?" + query(params);
        return pendingStore.save(state, verifier, properties.getPendingTtl())
                .thenReturn(new StartResult(url, state));
    }

    // ── Retour : échange du code ────────────────────────────────────────────

    /**
     * @param cookieState valeur du cookie posé au départ (lie le navigateur au parcours)
     */
    public Mono<SsoSession> exchange(String code, String state, String cookieState) {
        if (!isConfigured()) {
            return Mono.error(SsoException.unavailable());
        }
        if (cookieState == null || cookieState.isBlank()) {
            return Mono.error(SsoException.loginExpired());
        }
        // Usage unique : l'entrée est consommée AVANT toute vérification et tout appel au noyau.
        return pendingStore.take(cookieState)
                .onErrorMap(e -> !(e instanceof SsoException), e -> {
                    log.error("❌ [SSO] Lecture de la connexion en cours impossible : {}", e.getMessage());
                    return SsoException.unavailable();
                })
                .switchIfEmpty(Mono.error(SsoException::loginExpired))
                .flatMap(verifier -> {
                    if (code == null || code.isBlank() || state == null || !constantTimeEquals(state, cookieState)) {
                        return Mono.error(SsoException.invalidState());
                    }
                    return kernel.exchangeCode(code, properties.getRedirectUri(), verifier);
                })
                .flatMap(this::openSession);
    }

    // ── Déconnexion ─────────────────────────────────────────────────────────

    /** Révoque au noyau (best effort) et rend l'adresse de déconnexion du portail. */
    public Mono<String> logout(String accessToken, String refreshToken) {
        Mono<Void> revoke = accessToken == null || accessToken.isBlank()
                ? Mono.empty()
                : kernel.logout(accessToken, refreshToken)
                        .onErrorResume(e -> {
                            log.warn("⚠️ [SSO] Révocation au noyau impossible : {}", e.getMessage());
                            return Mono.empty();
                        });
        return revoke.then(Mono.fromSupplier(this::logoutUrl));
    }

    public String logoutUrl() {
        String back = properties.frontUrlOrDefault() + "/login";
        if (!notBlank(properties.getPortalUrl())) return back;
        return portalUrl() + "/logout?post_logout_redirect_uri=" + enc(back);
    }

    // ── Contextes de travail ────────────────────────────────────────────────

    public Mono<Map<String, Object>> contexts(String accessToken) {
        return kernel.listContexts(accessToken);
    }

    public Mono<SwitchOutcome> switchContext(String accessToken, UUID tenantId, UUID organizationId, UUID agencyId) {
        if (tenantId == null) {
            return Mono.error(new SsoException(SsoException.CONTEXT_NOT_AVAILABLE,
                    "Le tenant du contexte visé est obligatoire.", HttpStatus.BAD_REQUEST));
        }
        return kernel.switchContext(accessToken, tenantId, organizationId, agencyId)
                .flatMap(result -> {
                    if (result.mfaRequired()) {
                        return Mono.just(new SwitchOutcome(null, true, selectAccountUrl(organizationId, agencyId)));
                    }
                    return openSession(result.tokens()).map(s -> new SwitchOutcome(s, false, null));
                });
    }

    /** Départ SSO relatif (même backend) qui fera choisir le contexte sur le portail. */
    public static String selectAccountUrl(UUID organizationId, UUID agencyId) {
        StringBuilder url = new StringBuilder(START_PATH).append("?prompt=select_account");
        if (organizationId != null) url.append("&organization_id=").append(organizationId);
        if (agencyId != null) url.append("&agency_id=").append(agencyId);
        return url.toString();
    }

    // ── Outils ──────────────────────────────────────────────────────────────

    private Mono<SsoSession> openSession(SsoKernelPort.SsoTokens tokens) {
        String access = tokens.accessToken();
        return authUseCase.loginWithKernelTokens(access, tokens.refreshToken())
                .map(auth -> new SsoSession(
                        auth,
                        firstNonBlank(tokens.tenantId(), str(JwtClaims.tenantId(access))),
                        firstNonBlank(tokens.organizationId(), str(JwtClaims.organizationId(access))),
                        firstNonBlank(tokens.agencyId(), str(JwtClaims.agencyId(access)))));
    }

    String randomUrlSafe(int bytes) {
        byte[] buffer = new byte[bytes];
        random.nextBytes(buffer);
        return B64URL.encodeToString(buffer);
    }

    static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Comparaison en temps constant (MessageDigest.isEqual ne s'arrête pas au premier écart). */
    static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) return null;
        String v = value.trim();
        // UUID.fromString accepte des formes raccourcies (« 1-1-1-1-1 ») : forme canonique exigée.
        if (!v.matches("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")) return null;
        return UUID.fromString(v);
    }

    private static String query(Map<String, String> params) {
        StringJoiner joiner = new StringJoiner("&");
        params.forEach((k, v) -> joiner.add(enc(k) + "=" + enc(v)));
        return joiner.toString();
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String trimSlash(String url) {
        if (url == null) return null;
        String u = url.trim();
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String firstNonBlank(String a, String b) {
        return notBlank(a) ? a : b;
    }

    private static String str(UUID id) {
        return id == null ? null : id.toString();
    }
}
