package com.yowyob.fleet.infrastructure.config.security;

import com.yowyob.fleet.domain.model.SsoIdentity;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

/**
 * Lit l'identité One ID de l'appelant dans son jeton, sans dépendre de ce que
 * {@code JwtAuthenticationManager} / {@code AuthPrincipal} exposent (fichiers de l'agent A) :
 * la signature a déjà été vérifiée par la chaîne de sécurité, on ne fait que décoder la charge.
 * Noms de claims acceptés : ceux de la configuration OIDC du noyau ({@code organizationId},
 * {@code agencyId}, {@code tenantId}, {@code email}, {@code preferredUsername}) et leurs formes
 * courtes ({@code oid}, {@code aid}, {@code tid}).
 */
public final class SsoIdentityResolver {

    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults().build();

    private SsoIdentityResolver() {}

    public static SsoIdentity from(Authentication auth) {
        if (auth == null) {
            return null;
        }
        UUID principalId = null;
        String principalEmail = null;
        if (auth.getPrincipal() instanceof AuthPort.UserDetail user) {
            principalId = user.id();
            principalEmail = user.email();
        }
        String token = auth.getCredentials() instanceof String s ? strip(s) : null;
        JsonNode claims = decode(token);
        UUID sub = uuid(text(claims, "sub"));
        String email = firstNonBlank(text(claims, "email"), principalEmail);
        String username = firstNonBlank(text(claims, "preferredUsername"), text(claims, "preferred_username"));
        return new SsoIdentity(
                principalId != null ? principalId : sub,
                sub != null ? sub : principalId,
                email,
                username,
                uuid(firstNonBlank(text(claims, "tenantId"), text(claims, "tid"), text(claims, "tenant_id"))),
                uuid(firstNonBlank(text(claims, "organizationId"), text(claims, "oid"), text(claims, "organization_id"))),
                uuid(firstNonBlank(text(claims, "agencyId"), text(claims, "aid"), text(claims, "agency_id"))),
                token);
    }

    /** Jeton Bearer de la requête en cours (vide hors requête authentifiée : tâches planifiées, tests). */
    public static Mono<String> currentBearerToken() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> a.getCredentials() instanceof String s && !s.isBlank() ? Mono.just(strip(s)) : Mono.empty());
    }

    private static String strip(String token) {
        return token.startsWith("Bearer ") ? token.substring(7) : token;
    }

    static JsonNode decode(String token) {
        if (token == null) {
            return null;
        }
        String[] parts = token.split("\\.");
        if (parts.length < 2) {
            return null;
        }
        try {
            return JSON.readTree(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static UUID uuid(String value) {
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
