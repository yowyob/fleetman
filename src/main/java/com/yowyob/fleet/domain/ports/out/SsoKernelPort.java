package com.yowyob.fleet.domain.ports.out;

import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.UUID;

/**
 * Appels du noyau liés au SSO Yowyob One ID (échange du code, déconnexion, contextes de travail).
 * Les erreurs sont des {@link com.yowyob.fleet.domain.exception.SsoException} ou des
 * {@link com.yowyob.fleet.domain.exception.AuthException}.
 */
public interface SsoKernelPort {

    /** POST /oauth2/token (grant_type=authorization_code, client_secret_post, PKCE). */
    Mono<SsoTokens> exchangeCode(String code, String redirectUri, String codeVerifier);

    /** POST /api/auth/logout : révocation de la session au noyau (best effort côté appelant). */
    Mono<Void> logout(String accessToken, String refreshToken);

    /** GET /api/auth/me/contexts : objet {@code data} du noyau, relayé tel quel. */
    Mono<Map<String, Object>> listContexts(String accessToken);

    /** POST /api/auth/switch-context. */
    Mono<SwitchResult> switchContext(String accessToken, UUID tenantId, UUID organizationId, UUID agencyId);

    record SsoTokens(
            String accessToken,
            long expiresIn,
            String refreshToken,
            Long refreshExpiresIn,
            String tenantId,
            String organizationId,
            String agencyId,
            String userId) {}

    /** {@code mfaRequired=true} : le contexte visé exige un second facteur, passer par le portail. */
    record SwitchResult(boolean mfaRequired, SsoTokens tokens) {}
}
