package com.yowyob.fleet.infrastructure.config.security.integration;

import com.yowyob.fleet.domain.exception.IntegrationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Jetons d'accès des applications clientes : JWT signés HMAC-SHA256 par FleetMan.
 *
 * <p>La clé vient de {@code application.integration.token-secret} (variable INTEGRATION_TOKEN_SECRET,
 * au moins 32 caractères). Sans clé configurée, une clé aléatoire est tirée au démarrage : les jetons
 * restent valides tant que l'instance tourne, ce qui suffit en local mais pas avec plusieurs instances.
 */
@Component
@Slf4j
public class IntegrationTokenService {

    public static final String ISSUER = "fleetman";
    public static final String AUDIENCE = "fleetman-integration";

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();
    private static final String HEADER = B64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    private final ObjectMapper json = JsonMapper.builderWithJackson2Defaults().build();
    private final SecretKeySpec key;
    private final long ttlSeconds;
    private final Clock clock;

    /** Contenu vérifié d'un jeton. */
    public record Claims(UUID clientUuid, String clientId, Set<String> scopes, long expiresAt) {}

    /** Jeton émis. */
    public record IssuedToken(String value, long expiresIn, Set<String> scopes) {}

    @org.springframework.beans.factory.annotation.Autowired
    public IntegrationTokenService(@Value("${application.integration.token-secret:}") String secret,
                                   @Value("${application.integration.token-ttl-seconds:3600}") long ttlSeconds) {
        this(secret, ttlSeconds, Clock.systemUTC());
    }

    IntegrationTokenService(String secret, long ttlSeconds, Clock clock) {
        byte[] material;
        if (secret == null || secret.isBlank()) {
            material = new byte[32];
            new SecureRandom().nextBytes(material);
            log.warn("INTEGRATION_TOKEN_SECRET absent : clé de signature aléatoire, les jetons d'intégration "
                    + "ne survivent pas à un redémarrage et ne sont pas partagés entre instances.");
        } else {
            material = secret.getBytes(StandardCharsets.UTF_8);
            if (material.length < 32) {
                throw new IllegalStateException("INTEGRATION_TOKEN_SECRET doit faire au moins 32 caractères.");
            }
        }
        this.key = new SecretKeySpec(material, "HmacSHA256");
        this.ttlSeconds = ttlSeconds;
        this.clock = clock;
    }

    public IssuedToken issue(UUID clientUuid, String clientId, Set<String> scopes) {
        long now = clock.instant().getEpochSecond();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("iss", ISSUER);
        payload.put("aud", AUDIENCE);
        payload.put("sub", clientId);
        payload.put("cid", clientUuid.toString());
        payload.put("scope", String.join(" ", scopes));
        payload.put("iat", now);
        payload.put("exp", now + ttlSeconds);
        payload.put("jti", UUID.randomUUID().toString());
        String body = B64.encodeToString(json.writeValueAsBytes(payload));
        String signingInput = HEADER + "." + body;
        return new IssuedToken(signingInput + "." + B64.encodeToString(sign(signingInput)), ttlSeconds, scopes);
    }

    /** Vérifie signature, émetteur, audience et expiration ; lève INT_001 sinon. */
    public Claims verify(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3 || !HEADER.equals(parts[0])) {
                throw IntegrationException.invalidToken();
            }
            byte[] expected = sign(parts[0] + "." + parts[1]);
            if (!MessageDigest.isEqual(expected, B64D.decode(parts[2]))) {
                throw IntegrationException.invalidToken();
            }
            Map<?, ?> payload = json.readValue(B64D.decode(parts[1]), Map.class);
            long exp = ((Number) payload.get("exp")).longValue();
            if (!ISSUER.equals(payload.get("iss")) || !AUDIENCE.equals(payload.get("aud"))
                    || clock.instant().getEpochSecond() >= exp) {
                throw IntegrationException.invalidToken();
            }
            String scope = (String) payload.get("scope");
            Set<String> scopes = scope == null || scope.isBlank() ? Set.of() : Set.of(scope.split(" "));
            return new Claims(UUID.fromString((String) payload.get("cid")), (String) payload.get("sub"), scopes, exp);
        } catch (IntegrationException e) {
            throw e;
        } catch (RuntimeException e) {
            throw IntegrationException.invalidToken();
        }
    }

    private byte[] sign(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 indisponible", e);
        }
    }
}
