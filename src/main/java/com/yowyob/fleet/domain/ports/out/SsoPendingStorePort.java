package com.yowyob.fleet.domain.ports.out;

import reactor.core.publisher.Mono;

import java.time.Duration;

/** Connexions SSO en cours : {state -> vérificateur PKCE}, à usage unique et de courte durée. */
public interface SsoPendingStorePort {

    Mono<Void> save(String state, String verifier, Duration ttl);

    /** Lit ET supprime atomiquement l'entrée (vide si absente ou expirée). */
    Mono<String> take(String state);
}
