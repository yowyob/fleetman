package com.yowyob.fleet.infrastructure.support;

import com.yowyob.fleet.infrastructure.config.KernelCallSupport;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreaker;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;
import reactor.core.publisher.Mono;

import java.util.function.Function;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** KernelCallSupport backed by a circuit breaker that never opens: errors go straight to the fallback. */
public final class PassThroughCircuitBreaker {

    private PassThroughCircuitBreaker() {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static KernelCallSupport kernelCallSupport() {
        ReactiveCircuitBreakerFactory factory = mock(ReactiveCircuitBreakerFactory.class);
        ReactiveCircuitBreaker cb = mock(ReactiveCircuitBreaker.class);
        when(factory.create(anyString())).thenReturn(cb);
        when(cb.run(any(Mono.class), any(Function.class))).thenAnswer(inv -> {
            Mono call = inv.getArgument(0);
            Function<Throwable, Mono> fallback = inv.getArgument(1);
            return call.onErrorResume(fallback);
        });
        return new KernelCallSupport(factory);
    }
}
