package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.infrastructure.adapters.inbound.health.KernelHealthIndicator;
import com.yowyob.fleet.infrastructure.config.KernelTokenHolder;
import com.yowyob.fleet.infrastructure.support.StubExchange;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FakeGeofenceAndKernelHealthTest {

    @Test
    void fakeGeofence_returnsDeterministicStubs() {
        FakeGeofenceAdapter fake = new FakeGeofenceAdapter();
        UUID id = UUID.randomUUID();
        StepVerifier.create(fake.getSystemToken()).expectNext("fake-geofence-token").verifyComplete();
        StepVerifier.create(fake.synchronizeZone(mock(com.yowyob.fleet.domain.model.GeofenceZone.class))).expectNextCount(1).verifyComplete();
        StepVerifier.create(fake.updateRemoteZone("c", id, Map.of())).verifyComplete();
        StepVerifier.create(fake.deleteRemoteZone("c", id)).verifyComplete();
        StepVerifier.create(fake.checkPointInZone(id, 1.0, 2.0)).expectNext("INSIDE").verifyComplete();
        StepVerifier.create(fake.getZonesByOwner(id, "all")).assertNext(l -> assertTrue(l.isEmpty())).verifyComplete();
        StepVerifier.create(fake.listRemoteZones("all")).assertNext(l -> assertTrue(l.isEmpty())).verifyComplete();
        StepVerifier.create(fake.getRemoteZoneDetails("p", id))
                .assertNext(m -> assertEquals(id.toString(), m.get("id"))).verifyComplete();
        StepVerifier.create(fake.fetchRemoteAlerts(0, 10)).assertNext(m -> assertEquals(0, m.get("totalElements"))).verifyComplete();
        StepVerifier.create(fake.getZonesByManager(id, "all")).verifyComplete();
        StepVerifier.create(fake.registerVehicleAndAssignToZone(mock(com.yowyob.fleet.domain.model.Vehicle.class), id, "c")).verifyComplete();
        StepVerifier.create(fake.registerRemoteVehicle(mock(com.yowyob.fleet.domain.model.Vehicle.class))).expectNextCount(1).verifyComplete();
        StepVerifier.create(fake.addVehicleToZone("r", id, "c")).verifyComplete();
    }

    private final KernelTokenHolder tokens = mock(KernelTokenHolder.class);

    @Test
    void kernelHealth_upWhenReachable_degradedOn5xx_downOnAuthFailure() {
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("sys"));
        StubExchange ok = new StubExchange().on("GET /actuator/health", HttpStatus.OK, "{\"status\":\"UP\"}");
        StepVerifier.create(new KernelHealthIndicator(tokens, ok.webClient(), "http://kernel").health())
                .assertNext(h -> {
                    assertEquals(Status.UP, h.getStatus());
                    assertEquals("reachable", h.getDetails().get("healthEndpoint"));
                })
                .verifyComplete();
        assertEquals("Bearer sys", ok.last().headers().getFirst("Authorization"));

        StubExchange broken = new StubExchange().on("GET /actuator/health", HttpStatus.INTERNAL_SERVER_ERROR, "{}");
        StepVerifier.create(new KernelHealthIndicator(tokens, broken.webClient(), "http://kernel").health())
                .assertNext(h -> assertEquals(Status.UP, h.getStatus())).verifyComplete();

        StubExchange forbidden = new StubExchange().on("GET /actuator/health", HttpStatus.FORBIDDEN, "{}");
        StepVerifier.create(new KernelHealthIndicator(tokens, forbidden.webClient(), "http://kernel").health())
                .assertNext(h -> assertEquals(Status.DOWN, h.getStatus())).verifyComplete();

        when(tokens.getValidAccessToken()).thenReturn(Mono.error(new IllegalStateException("bad owner password")));
        StepVerifier.create(new KernelHealthIndicator(tokens, ok.webClient(), "http://kernel").health())
                .assertNext(h -> {
                    assertEquals(Status.DOWN, h.getStatus());
                    assertEquals("bad owner password", h.getDetails().get("auth"));
                })
                .verifyComplete();
    }
}
