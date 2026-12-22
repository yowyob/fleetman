package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisSsoPendingStoreTest {

    @SuppressWarnings("unchecked")
    private final ReactiveValueOperations<String, String> ops = mock(ReactiveValueOperations.class);
    private final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);

    @Test
    void save_setsHashedKeyWithTtl_andTakeUsesGetDel() {
        when(redis.opsForValue()).thenReturn(ops);
        String key = RedisSsoPendingStore.key("state-1");
        assertTrue(key.startsWith("fleetman:sso:pending:"));
        assertFalse(key.contains("state-1"), "state non stocké en clair");
        assertEquals(RedisSsoPendingStore.PREFIX.length() + 64, key.length());

        when(ops.set(key, "ver", Duration.ofMinutes(10))).thenReturn(Mono.just(true));
        when(ops.getAndDelete(key)).thenReturn(Mono.just("ver"));
        RedisSsoPendingStore store = new RedisSsoPendingStore(redis);

        StepVerifier.create(store.save("state-1", "ver", Duration.ofMinutes(10))).verifyComplete();
        verify(ops).set(key, "ver", Duration.ofMinutes(10));
        StepVerifier.create(store.take("state-1")).expectNext("ver").verifyComplete();
        verify(ops).getAndDelete(key);
        StepVerifier.create(store.take(" ")).verifyComplete();
    }

    @Test
    void save_failsWhenRedisRefuses() {
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.set(RedisSsoPendingStore.key("s"), "v", Duration.ofMinutes(1))).thenReturn(Mono.just(false));
        StepVerifier.create(new RedisSsoPendingStore(redis).save("s", "v", Duration.ofMinutes(1)))
                .expectError(IllegalStateException.class).verify();
    }
}
