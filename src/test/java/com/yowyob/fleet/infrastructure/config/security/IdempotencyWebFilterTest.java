package com.yowyob.fleet.infrastructure.config.security;

import tools.jackson.databind.ObjectMapper;
import com.yowyob.fleet.application.service.IdempotencyService;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.SyncMutationEntity;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class IdempotencyWebFilterTest {

    private final IdempotencyService service = mock(IdempotencyService.class);
    private final InternalSyncCallMarker marker = new InternalSyncCallMarker();
    private final IdempotencyWebFilter filter = new IdempotencyWebFilter(service, new ObjectMapper(), marker);
    private final AtomicInteger chainCalls = new AtomicInteger();
    private final AtomicReference<String> seenBody = new AtomicReference<>();
    private final UUID userId = UUID.randomUUID();
    private final UUID key = UUID.randomUUID();

    /** Chain that echoes a JSON entity with an id, like a real create endpoint. */
    private final WebFilterChain echoChain = ex -> Mono.defer(() -> {
        chainCalls.incrementAndGet();
        return DataBufferUtils.join(ex.getRequest().getBody())
                .map(b -> {
                    byte[] bytes = new byte[b.readableByteCount()];
                    b.read(bytes);
                    return new String(bytes, StandardCharsets.UTF_8);
                })
                .defaultIfEmpty("")
                .flatMap(body -> {
                    seenBody.set(body);
                    ex.getResponse().setStatusCode(HttpStatus.CREATED);
                    DataBuffer out = ex.getResponse().bufferFactory()
                            .wrap(("{\"data\":{\"id\":\"" + userId + "\"}}").getBytes(StandardCharsets.UTF_8));
                    return ex.getResponse().writeWith(Mono.just(out));
                });
    });

    private Mono<Void> run(MockServerWebExchange exchange, boolean authenticated) {
        Mono<Void> m = filter.filter(exchange, echoChain);
        return authenticated ? m.contextWrite(ReactiveSecurityContextHolder.withAuthentication(TestAuth.manager(userId))) : m;
    }

    private MockServerWebExchange post(String path, String keyHeader, String body) {
        MockServerHttpRequest.BodyBuilder b = MockServerHttpRequest.post(path).contentType(MediaType.APPLICATION_JSON);
        if (keyHeader != null) b.header("Idempotency-Key", keyHeader);
        return MockServerWebExchange.from(b.body(body));
    }

    @Test
    void readsExcludedPathsAndMissingKey_passThrough() {
        StepVerifier.create(run(MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/vehicles")
                .header("Idempotency-Key", key.toString())), true)).verifyComplete();
        StepVerifier.create(run(post("/api/v1/auth/login", key.toString(), "{}"), true)).verifyComplete();
        StepVerifier.create(run(post("/api/v1/sync/mutations", key.toString(), "{}"), true)).verifyComplete();
        StepVerifier.create(run(post("/api/v1/kyc/verify", key.toString(), "{}"), true)).verifyComplete();
        StepVerifier.create(run(post("/api/v1/vehicles", null, "{}"), true)).verifyComplete();
        assertEquals(5, chainCalls.get());
        verifyNoInteractions(service);
    }

    @Test
    void internalReplayWithSecretMarker_bypassesFilter_butForgedMarkerDoesNot() {
        MockServerWebExchange internal = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/vehicles")
                .header("Idempotency-Key", key.toString())
                .header(InternalSyncCallMarker.HEADER, marker.value()).body("{}"));
        StepVerifier.create(run(internal, true)).verifyComplete();
        verifyNoInteractions(service);

        when(service.find(key, userId)).thenReturn(Mono.empty());
        when(service.save(any(), any(), any(), any(), any(), anyInt(), any(), any())).thenReturn(Mono.empty());
        MockServerWebExchange forged = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/vehicles")
                .header("Idempotency-Key", key.toString())
                .header(InternalSyncCallMarker.HEADER, "true").body("{}"));
        StepVerifier.create(run(forged, true)).verifyComplete();
        verify(service).find(key, userId);
    }

    @Test
    void invalidKey_isRejected400() {
        MockServerWebExchange ex = post("/api/v1/vehicles", "not-a-uuid", "{}");
        StepVerifier.create(run(ex, true)).verifyComplete();
        assertEquals(HttpStatus.BAD_REQUEST, ex.getResponse().getStatusCode());
        assertEquals(0, chainCalls.get());
    }

    @Test
    void anonymousRequest_passesThroughOnce() {
        StepVerifier.create(run(post("/api/v1/vehicles", key.toString(), "{}"), false)).verifyComplete();
        assertEquals(1, chainCalls.get());
        verifyNoInteractions(service);
    }

    @Test
    void firstExecution_runsChainOnceReplaysBodyAndRecordsResponse() {
        when(service.find(key, userId)).thenReturn(Mono.empty());
        when(service.save(any(), any(), any(), any(), any(), anyInt(), any(), any())).thenReturn(Mono.empty());
        MockServerWebExchange ex = post("/api/v1/vehicles", key.toString(), "{\"plate\":\"LT-1\"}");

        StepVerifier.create(run(ex, true)).verifyComplete();

        assertEquals(1, chainCalls.get());
        assertEquals("{\"plate\":\"LT-1\"}", seenBody.get());
        assertEquals(HttpStatus.CREATED, ex.getResponse().getStatusCode());
        verify(service).save(eq(key), eq(userId), eq("POST"), eq("/api/v1/vehicles"),
                eq(Map.of("plate", "LT-1")), eq(201), any(), eq(userId));
    }

    @Test
    void saveFailure_stillReturnsTheResponse() {
        when(service.find(key, userId)).thenReturn(Mono.empty());
        when(service.save(any(), any(), any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(Mono.error(new IllegalStateException("db down")));
        MockServerWebExchange ex = post("/api/v1/vehicles", key.toString(), "plain text");
        StepVerifier.create(run(ex, true)).verifyComplete();
        assertTrue(ex.getResponse().getBodyAsString().block().contains(userId.toString()));
    }

    @Test
    void duplicateWithSamePayload_replaysStoredResponseWithoutCallingChain() {
        SyncMutationEntity stored = new SyncMutationEntity();
        stored.setResponseStatus(201);
        stored.setResponseBody("{\"id\":\"x\"}");
        when(service.find(key, userId)).thenReturn(Mono.just(stored));
        when(service.samePayload(eq(stored), any())).thenReturn(true);
        MockServerWebExchange ex = post("/api/v1/vehicles", key.toString(), "{\"a\":1}");

        StepVerifier.create(run(ex, true)).verifyComplete();

        assertEquals(0, chainCalls.get());
        assertEquals(HttpStatus.CREATED, ex.getResponse().getStatusCode());
        assertEquals("{\"id\":\"x\"}", ex.getResponse().getBodyAsString().block());
        verify(service, never()).save(any(), any(), any(), any(), any(), anyInt(), any(), any());
    }

    @Test
    void duplicateWithDifferentPayload_isRejected422() {
        SyncMutationEntity stored = new SyncMutationEntity();
        stored.setResponseStatus(201);
        when(service.find(key, userId)).thenReturn(Mono.just(stored));
        when(service.samePayload(eq(stored), any())).thenReturn(false);
        MockServerWebExchange ex = post("/api/v1/vehicles", key.toString(), "{\"a\":2}");
        StepVerifier.create(run(ex, true)).verifyComplete();
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getResponse().getStatusCode());
        assertEquals(0, chainCalls.get());
    }

    @Test
    void sameKeyWhileTheFirstRequestRuns_isAskedToRetryInsteadOfExecutingTwice() {
        when(service.find(key, userId)).thenReturn(Mono.empty());
        when(service.save(any(), any(), any(), any(), any(), anyInt(), any(), any())).thenReturn(Mono.empty());
        reactor.core.publisher.Sinks.Empty<Void> release = reactor.core.publisher.Sinks.empty();
        WebFilterChain slowChain = ex -> Mono.defer(() -> {
            chainCalls.incrementAndGet();
            return release.asMono();
        });
        reactor.util.context.Context auth = reactor.util.context.Context.of(
                ReactiveSecurityContextHolder.withAuthentication(TestAuth.manager(userId)));
        MockServerWebExchange first = post("/api/v1/incidents", key.toString(), "{\"a\":1}");
        reactor.core.Disposable running = filter.filter(first, slowChain).contextWrite(auth).subscribe();

        MockServerWebExchange second = post("/api/v1/incidents", key.toString(), "{\"a\":1}");
        StepVerifier.create(filter.filter(second, slowChain).contextWrite(auth)).verifyComplete();
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, second.getResponse().getStatusCode());
        assertEquals("1", second.getResponse().getHeaders().getFirst("Retry-After"));
        assertEquals(1, chainCalls.get());

        release.tryEmitEmpty();
        running.dispose();
        // Once the first one is over, the key is free again.
        MockServerWebExchange third = post("/api/v1/incidents", key.toString(), "{\"a\":1}");
        StepVerifier.create(run(third, true)).verifyComplete();
        assertEquals(HttpStatus.CREATED, third.getResponse().getStatusCode());
    }

    @Test
    void appliedTwiceOnTheSameRequest_handlesTheKeyOnceAndExecutesOnce() {
        when(service.find(key, userId)).thenReturn(Mono.empty());
        when(service.save(any(), any(), any(), any(), any(), anyInt(), any(), any())).thenReturn(Mono.empty());
        MockServerWebExchange ex = post("/api/v1/incidents", key.toString(), "{\"a\":1}");
        // The bean runs as a global filter and again inside the security chain.
        WebFilterChain nested = e -> filter.filter(e, echoChain);
        StepVerifier.create(filter.filter(ex, nested)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(TestAuth.manager(userId)))).verifyComplete();
        assertEquals(HttpStatus.CREATED, ex.getResponse().getStatusCode());
        assertEquals(1, chainCalls.get());
        org.mockito.Mockito.verify(service, org.mockito.Mockito.times(1)).save(any(), any(), any(), any(), any(), anyInt(), any(), any());
    }
}
