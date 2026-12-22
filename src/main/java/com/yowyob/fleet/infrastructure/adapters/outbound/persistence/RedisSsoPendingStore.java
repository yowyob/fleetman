package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.ports.out.SsoPendingStorePort;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Connexions SSO en cours dans Redis : clé {@code fleetman:sso:pending:<sha256(state)>}, valeur =
 * vérificateur PKCE, avec expiration. {@link #take} utilise GETDEL (Redis 6.2+) : une entrée ne
 * peut servir qu'une fois, même si deux échanges arrivent en même temps.
 */
public class RedisSsoPendingStore implements SsoPendingStorePort {

    static final String PREFIX = "fleetman:sso:pending:";

    private final ReactiveStringRedisTemplate redis;

    public RedisSsoPendingStore(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public Mono<Void> save(String state, String verifier, Duration ttl) {
        return redis.opsForValue().set(key(state), verifier, ttl)
                .flatMap(ok -> Boolean.TRUE.equals(ok)
                        ? Mono.<Void>empty()
                        : Mono.error(new IllegalStateException("Connexion SSO non enregistrée")));
    }

    @Override
    public Mono<String> take(String state) {
        if (state == null || state.isBlank()) return Mono.empty();
        return redis.opsForValue().getAndDelete(key(state));
    }

    /** Le state n'est pas stocké en clair : une lecture de Redis ne suffit pas à rejouer un retour. */
    static String key(String state) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(state.getBytes(StandardCharsets.UTF_8));
            return PREFIX + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
