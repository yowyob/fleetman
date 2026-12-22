package com.yowyob.fleet.infrastructure.support;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Publisher wrappers that remember whether they were subscribed. Used to check that a use case
 * call guarded by an access check is never executed when the check fails (the use case method
 * may be invoked eagerly while assembling the chain, but its result must not be subscribed).
 */
public final class Tracked<T> {

    private final AtomicBoolean subscribed = new AtomicBoolean();
    private final T value;

    private Tracked(T value) {
        this.value = value;
    }

    public static <T> Tracked<T> of(T value) {
        return new Tracked<>(value);
    }

    public Mono<T> mono() {
        return Mono.defer(() -> {
            subscribed.set(true);
            return Mono.justOrEmpty(value);
        });
    }

    public Flux<T> flux() {
        return Flux.defer(() -> {
            subscribed.set(true);
            return Flux.just(value);
        });
    }

    public boolean wasSubscribed() {
        return subscribed.get();
    }
}
