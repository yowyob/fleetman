package com.yowyob.fleet.infrastructure.adapters.outbound.messaging;

import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.ports.out.IntegrationEventPort;
import com.yowyob.fleet.infrastructure.messaging.EventCodec;
import com.yowyob.fleet.infrastructure.messaging.EventEnvelope;
import com.yowyob.fleet.infrastructure.messaging.EventHeaders;
import com.yowyob.fleet.infrastructure.messaging.VersionedEventPublisher;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import reactor.test.StepVerifier;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Wire format of the events published for client applications (contract fleetman-events.v1). */
class KafkaIntegrationEventAdapterTest {

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, Object> producer = mock(KafkaTemplate.class);
    private final KafkaIntegrationEventAdapter adapter = new KafkaIntegrationEventAdapter(
            new VersionedEventPublisher(producer, Duration.ofSeconds(1)), "fleet-mission-events", "fleet-resource-events");

    private final UUID tenant = UUID.randomUUID();
    private final UUID mission = UUID.randomUUID();

    @SuppressWarnings("unchecked")
    private ProducerRecord<String, Object> sent() {
        ArgumentCaptor<ProducerRecord<String, Object>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(producer).send(captor.capture());
        return captor.getValue();
    }

    private static JsonNode json(ProducerRecord<String, Object> record) {
        return EventCodec.objectMapper().readTree(EventCodec.toJson(record.value()));
    }

    private static Set<String> fields(JsonNode node) {
        return Set.copyOf(node.propertyNames());
    }

    private void accept() {
        when(producer.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    @DisplayName("fleet.mission.status-changed v1: mission topic, key = mission id, envelope and payload of the contract")
    void missionStatusChanged() {
        accept();
        UUID request = UUID.randomUUID();
        var event = new IntegrationEventPort.MissionStatusChanged(mission, "TRJ-2026-0233", UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), "SCHEDULED", "DEPARTED", false, null, request,
                List.of(new ExternalReference("my-app", "parcel", "PKG-1")), tenant, "corr-42");

        StepVerifier.create(adapter.missionStatusChanged(event)).verifyComplete();

        ProducerRecord<String, Object> record = sent();
        assertEquals("fleet-mission-events", record.topic());
        assertEquals(mission.toString(), record.key());
        assertEquals("fleet.mission.status-changed", EventHeaders.lastValue(record.headers(), EventHeaders.EVENT_TYPE));
        assertEquals("1", EventHeaders.lastValue(record.headers(), EventHeaders.EVENT_VERSION));
        assertEquals("corr-42", EventHeaders.lastValue(record.headers(), EventHeaders.CORRELATION_ID));
        EventEnvelope<?> envelope = assertInstanceOf(EventEnvelope.class, record.value());
        assertEquals(envelope.eventId().toString(), EventHeaders.lastValue(record.headers(), EventHeaders.EVENT_ID));

        JsonNode root = json(record);
        assertEquals("fleet.mission.status-changed", root.get("eventType").asString());
        assertEquals(1, root.get("eventVersion").asInt());
        assertEquals("fleetman", root.get("source").asString());
        assertEquals(tenant.toString(), root.get("tenantId").asString());
        assertEquals("corr-42", root.get("correlationId").asString());
        assertTrue(root.get("occurredAt").isString(), "ISO-8601 date");
        JsonNode payload = root.get("payload");
        assertEquals(Set.of("missionId", "missionCode", "fleetId", "vehicleId", "driverId", "previousStatus", "status",
                "interrupted", "reason", "assignmentRequestId", "references"), fields(payload));
        assertEquals("TRJ-2026-0233", payload.get("missionCode").asString());
        assertEquals("SCHEDULED", payload.get("previousStatus").asString());
        assertEquals("DEPARTED", payload.get("status").asString());
        assertFalse(payload.get("interrupted").asBoolean());
        assertTrue(payload.get("reason").isNull());
        assertEquals(request.toString(), payload.get("assignmentRequestId").asString());
        assertEquals("PKG-1", payload.get("references").get(0).get("id").asString());
        assertEquals(Set.of("system", "type", "id"), fields(payload.get("references").get(0)));
    }

    @Test
    @DisplayName("fleet.mission.stop-updated v1: keyed by its mission (ordered with the mission events), references default to []")
    void missionStopUpdated() {
        accept();
        UUID stop = UUID.randomUUID();
        Instant at = Instant.parse("2026-11-24T10:15:00Z");
        var event = new IntegrationEventPort.MissionStopUpdated(mission, stop, 2, "FAILED", at, "ABSENT", null, tenant, null);

        StepVerifier.create(adapter.missionStopUpdated(event)).verifyComplete();

        ProducerRecord<String, Object> record = sent();
        assertEquals("fleet-mission-events", record.topic());
        assertEquals(mission.toString(), record.key());
        assertNull(record.headers().lastHeader(EventHeaders.CORRELATION_ID));
        JsonNode root = json(record);
        assertEquals("fleet.mission.stop-updated", root.get("eventType").asString());
        assertFalse(root.has("correlationId"));
        JsonNode payload = root.get("payload");
        assertEquals(Set.of("missionId", "stopId", "sequence", "status", "at", "failureReason", "references"), fields(payload));
        assertEquals(2, payload.get("sequence").asInt());
        assertEquals("2026-11-24T10:15:00Z", payload.get("at").asString());
        assertEquals("ABSENT", payload.get("failureReason").asString());
        assertTrue(payload.get("references").isArray());
        assertEquals(0, payload.get("references").size());
    }

    @Test
    @DisplayName("fleet.assignment-request.decided v1: mission topic, key = request id")
    void assignmentRequestDecided() {
        accept();
        UUID request = UUID.randomUUID();
        var event = new IntegrationEventPort.AssignmentRequestDecided(request, "EXT-9", "REFUSED", null, null, null,
                "TRP_013", "Aucun véhicule libre", tenant, "corr-1");

        StepVerifier.create(adapter.assignmentRequestDecided(event)).verifyComplete();

        ProducerRecord<String, Object> record = sent();
        assertEquals("fleet-mission-events", record.topic());
        assertEquals(request.toString(), record.key());
        JsonNode payload = json(record).get("payload");
        assertEquals(Set.of("requestId", "externalRef", "decision", "missionId", "vehicleId", "driverId", "refusalCode",
                "refusalReason"), fields(payload));
        assertEquals("REFUSED", payload.get("decision").asString());
        assertEquals("TRP_013", payload.get("refusalCode").asString());
    }

    @Test
    @DisplayName("fleet.vehicle.status-changed v1: resource topic, key = vehicle id")
    void vehicleStatusChanged() {
        accept();
        UUID vehicle = UUID.randomUUID();
        var event = new IntegrationEventPort.VehicleStatusChanged(vehicle, UUID.randomUUID(), "LT 123 AB", "AVAILABLE",
                "MAINTENANCE", "incident:x", tenant);

        StepVerifier.create(adapter.vehicleStatusChanged(event)).verifyComplete();

        ProducerRecord<String, Object> record = sent();
        assertEquals("fleet-resource-events", record.topic());
        assertEquals(vehicle.toString(), record.key());
        JsonNode root = json(record);
        assertEquals("fleet.vehicle.status-changed", root.get("eventType").asString());
        assertEquals(Set.of("vehicleId", "fleetId", "licensePlate", "previousStatus", "status", "reason"),
                fields(root.get("payload")));
        assertEquals("MAINTENANCE", root.get("payload").get("status").asString());
    }

    @Test
    @DisplayName("A Kafka failure never reaches the business action")
    void failureIsSwallowed() {
        when(producer.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));
        StepVerifier.create(adapter.vehicleStatusChanged(new IntegrationEventPort.VehicleStatusChanged(UUID.randomUUID(),
                null, null, "AVAILABLE", "ON_TRIP", null, null))).verifyComplete();
        when(producer.send(any(ProducerRecord.class))).thenThrow(new IllegalStateException("no metadata"));
        StepVerifier.create(adapter.missionStatusChanged(new IntegrationEventPort.MissionStatusChanged(mission, "T", null,
                null, null, "DEPARTED", "ARRIVED", false, null, null, null, null, null))).verifyComplete();
    }
}
