package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.yowyob.fleet.domain.model.GeofencePoint;
import com.yowyob.fleet.domain.model.GeofenceZone;
import com.yowyob.fleet.domain.model.Vehicle;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.GeofenceApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.GeofenceAuthClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Legacy external geofence engine adapter (JSON payloads come as Jackson trees from the HTTP interface). */
class GeofenceApiAdapterTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final GeofenceApiClient api = mock(GeofenceApiClient.class);
    private final GeofenceAuthClient auth = mock(GeofenceAuthClient.class);
    private final GeofenceApiAdapter adapter = new GeofenceApiAdapter(api, auth);
    private final UUID id = UUID.randomUUID();

    private static JsonNode json(String raw) {
        try {
            return JSON.readTree(raw);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    @BeforeEach
    void login() {
        ReflectionTestUtils.setField(adapter, "systemUser", "sys");
        ReflectionTestUtils.setField(adapter, "systemPass", "pw");
        when(auth.login(any())).thenReturn(Mono.just(Map.of("token", "geo-system-token")));
    }

    private GeofenceZone zone(String type, List<GeofencePoint> vertices) {
        return new GeofenceZone(null, null, UUID.randomUUID(), "Depot", null, type, 3.8, 11.5, null, true,
                LocalTime.of(8, 0), LocalTime.of(18, 0), null, null, null, null, null, true, null, null, vertices);
    }

    @Test
    void systemToken_isFetchedOnceAndCached() {
        StepVerifier.create(adapter.getSystemToken()).expectNext("Bearer geo-system-token").verifyComplete();
        StepVerifier.create(adapter.getSystemToken()).expectNext("Bearer geo-system-token").verifyComplete();
        verify(auth, times(1)).login(Map.of("type", "username", "username", "sys", "password", "pw"));

        GeofenceApiAdapter other = new GeofenceApiAdapter(api, auth);
        ReflectionTestUtils.setField(other, "systemUser", "sys");
        ReflectionTestUtils.setField(other, "systemPass", "pw");
        when(auth.login(any())).thenReturn(Mono.just(Map.of("accessToken", "acc")));
        StepVerifier.create(other.getSystemToken()).expectNext("Bearer acc").verifyComplete();
    }

    @Test
    @SuppressWarnings("unchecked")
    void synchronizeCircle_sendsCenterAndDefaultRadius() {
        when(api.createZone(any(), eq("Bearer geo-system-token"))).thenReturn(Mono.just(json("{\"id\":\"" + id + "\"}")));
        StepVerifier.create(adapter.synchronizeZone(zone("CIRCLE", null))).expectNext(id).verifyComplete();
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(api).createZone(body.capture(), eq("Bearer geo-system-token"));
        Map<String, Object> req = (Map<String, Object>) body.getValue();
        assertEquals("circle", req.get("type"));
        assertEquals(100.0, req.get("radius"));
        assertEquals("08:00", req.get("startTime"));
        assertEquals("", req.get("description"));
        assertEquals(List.of(11.5, 3.8), ((Map<String, Object>) req.get("center")).get("coordinates"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void synchronizePolygon_closesTheRing() {
        when(api.createZone(any(), anyString())).thenReturn(Mono.just(json("{\"id\":\"" + id + "\"}")));
        List<GeofencePoint> pts = List.of(new GeofencePoint(null, 1.0, 2.0, 0), new GeofencePoint(null, 1.0, 3.0, 1),
                new GeofencePoint(null, 2.0, 3.0, 2));
        StepVerifier.create(adapter.synchronizeZone(zone("POLYGON", pts))).expectNext(id).verifyComplete();
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(api).createZone(body.capture(), anyString());
        Map<String, Object> polygon = (Map<String, Object>) ((Map<String, Object>) body.getValue()).get("polygon");
        List<List<List<Double>>> coords = (List<List<List<Double>>>) polygon.get("coordinates");
        assertEquals(4, coords.get(0).size());
        assertEquals(coords.get(0).get(0), coords.get(0).get(3));
    }

    @Test
    void synchronize_failsWithoutValidRemoteId() {
        when(api.createZone(any(), anyString())).thenReturn(Mono.just(json("{}")));
        StepVerifier.create(adapter.synchronizeZone(zone("POLYGON", null))).expectError(RuntimeException.class).verify();
        when(api.createZone(any(), anyString())).thenReturn(Mono.just(json("{\"id\":\"nope\"}")));
        StepVerifier.create(adapter.synchronizeZone(zone("POLYGON", null))).expectError(RuntimeException.class).verify();
    }

    @Test
    void zoneDetails_useShortTypeAndWrapRemoteErrors() {
        when(api.getZoneById("c", id, "Bearer geo-system-token")).thenReturn(Mono.just(json("{\"title\":\"Depot\"}")));
        StepVerifier.create(adapter.getRemoteZoneDetails("circle", id))
                .assertNext(m -> assertEquals("Depot", m.get("title"))).verifyComplete();
        when(api.getZoneById("p", id, "Bearer geo-system-token")).thenReturn(Mono.error(WebClientResponseException.create(404, "x",
                new HttpHeaders(), "missing".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)));
        StepVerifier.create(adapter.getRemoteZoneDetails(null, id))
                .expectErrorSatisfies(e -> assertTrue(e.getMessage().contains("missing"))).verify();
        when(api.getZoneById("p", id, "Bearer geo-system-token")).thenReturn(Mono.error(new IllegalStateException("boom")));
        StepVerifier.create(adapter.getRemoteZoneDetails("polygon", id)).expectError(IllegalStateException.class).verify();
    }

    @Test
    void zoneListings_acceptArraysGroupedAndPagedShapes() {
        UUID owner = UUID.randomUUID();
        when(api.getCircles(isNull(), anyString())).thenReturn(Mono.just(json("[{\"id\":1},{\"id\":2}]")));
        when(api.getPolygons(eq(owner), anyString())).thenReturn(Mono.just(json("{\"content\":[{\"id\":3}]}")));
        when(api.getAllZones(isNull(), anyString())).thenReturn(Mono.just(json("{\"polygons\":[{\"id\":4}],\"circles\":[{\"id\":5}]}")));
        when(api.getAllZones(eq(owner), anyString())).thenReturn(Mono.just(json("{\"unexpected\":true}")));
        StepVerifier.create(adapter.listRemoteZones("circles")).assertNext(l -> assertEquals(2, l.size())).verifyComplete();
        StepVerifier.create(adapter.getZonesByOwner(owner, "polygons")).assertNext(l -> assertEquals(3, l.get(0).get("id"))).verifyComplete();
        StepVerifier.create(adapter.listRemoteZones("all")).assertNext(l -> assertEquals(2, l.size())).verifyComplete();
        StepVerifier.create(adapter.getZonesByOwner(owner, null)).assertNext(l -> assertTrue(l.isEmpty())).verifyComplete();
        StepVerifier.create(adapter.getZonesByManager(owner, "all")).expectNextCount(2).verifyComplete();
    }

    @Test
    void zoneMutationsAlertsAndPointChecks() {
        when(api.updateZone(eq("c"), eq(id), any(), anyString())).thenReturn(Mono.empty());
        when(api.deleteZone("p", id, "Bearer geo-system-token")).thenReturn(Mono.empty());
        when(api.getAlerts(0, 10, "Bearer geo-system-token")).thenReturn(Mono.just(Map.of("content", List.of())));
        when(api.checkPoint(id.toString(), 3.8, 11.5, "Bearer geo-system-token")).thenReturn(Mono.just("INSIDE"));
        StepVerifier.create(adapter.updateRemoteZone("c", id, Map.of("title", "X"))).verifyComplete();
        StepVerifier.create(adapter.deleteRemoteZone("polygon", id)).verifyComplete();
        StepVerifier.create(adapter.fetchRemoteAlerts(0, 10)).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.checkPointInZone(id, 3.8, 11.5)).expectNext("INSIDE").verifyComplete();
    }

    @Test
    void vehicleRegistration_extractsIdFromSeveralResponseShapes() {
        Vehicle v = mock(Vehicle.class);
        when(v.licensePlate()).thenReturn("LT-1");
        when(api.createVehicle(any(), anyString())).thenReturn(Mono.just(json("{\"_id\":\"r1\"}")),
                Mono.just(json("{\"data\":{\"id\":\"r2\"}}")), Mono.just(json("{}")));
        StepVerifier.create(adapter.registerRemoteVehicle(v)).expectNext("r1").verifyComplete();
        StepVerifier.create(adapter.registerRemoteVehicle(v)).expectNext("r2").verifyComplete();
        StepVerifier.create(adapter.registerRemoteVehicle(v)).expectError(RuntimeException.class).verify();

        when(api.createVehicle(any(), anyString())).thenReturn(Mono.just(json("{\"id\":\"r3\"}")), Mono.just(json("{}")));
        when(api.addVehicleToZone("r3", "c", id, "Bearer geo-system-token")).thenReturn(Mono.empty());
        StepVerifier.create(adapter.registerVehicleAndAssignToZone(v, id, "CIRCLE")).verifyComplete();
        StepVerifier.create(adapter.registerVehicleAndAssignToZone(v, id, "CIRCLE")).expectError(RuntimeException.class).verify();
        when(api.addVehicleToZone("r9", "p", id, "Bearer geo-system-token")).thenReturn(Mono.empty());
        StepVerifier.create(adapter.addVehicleToZone("r9", id, null)).verifyComplete();
    }
}
