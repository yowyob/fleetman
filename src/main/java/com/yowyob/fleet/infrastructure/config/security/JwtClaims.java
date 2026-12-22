package com.yowyob.fleet.infrastructure.config.security;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

/**
 * Lecture des claims d'un JWT du noyau SANS vérification de signature : à n'utiliser que sur un
 * jeton déjà vérifié (credentials d'une Authentication) ou reçu directement du noyau.
 */
public final class JwtClaims {

    private static final ObjectMapper MAPPER = JsonMapper.builderWithJackson2Defaults().build();

    private JwtClaims() {}

    /** Première valeur texte non vide parmi les claims nommés, ou null. */
    public static String text(String token, String... names) {
        JsonNode payload = payload(token);
        if (payload == null) return null;
        for (String name : names) {
            JsonNode value = payload.get(name);
            if (value != null && !value.isNull() && value.isValueNode()) {
                String text = value.asString();
                if (text != null && !text.isBlank() && !"null".equalsIgnoreCase(text)) return text;
            }
        }
        return null;
    }

    public static UUID uuid(String token, String... names) {
        String value = text(token, names);
        if (value == null) return null;
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Agence de la session (claim {@code agencyId} ou {@code aid}), null pour toute l'organisation. */
    public static UUID agencyId(String token) {
        return uuid(token, "agencyId", "aid");
    }

    public static UUID organizationId(String token) {
        return uuid(token, "organizationId", "oid");
    }

    public static UUID tenantId(String token) {
        return uuid(token, "tenantId", "tid");
    }

    private static JsonNode payload(String token) {
        if (token == null) return null;
        String raw = token.startsWith("Bearer ") ? token.substring(7) : token;
        String[] parts = raw.split("\\.");
        if (parts.length < 2) return null;
        try {
            return MAPPER.readTree(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }
}
