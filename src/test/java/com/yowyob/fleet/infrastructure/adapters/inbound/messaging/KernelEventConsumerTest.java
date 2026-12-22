package com.yowyob.fleet.infrastructure.adapters.inbound.messaging;

import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FleetR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.messaging.EventCodec;
import com.yowyob.fleet.infrastructure.messaging.IncomingEvent;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class KernelEventConsumerTest {

    private final VehicleLocalR2dbcRepository vehicles = mock(VehicleLocalR2dbcRepository.class);
    private final KernelEventConsumer consumer = new KernelEventConsumer(mock(FleetR2dbcRepository.class),
            vehicles, mock(DriverR2dbcRepository.class), mock(UserLocalR2dbcRepository.class),
            com.yowyob.fleet.application.service.integration.IntegrationEventRecorder.disabled());

    private static ConsumerRecord<String, String> raw(String json) {
        return new ConsumerRecord<>("iwm.events.business", 0, 1L, -1L, TimestampType.CREATE_TIME, -1, -1,
                "k", json, new RecordHeaders(), Optional.empty());
    }

    @Test
    void kernelBusinessEvent_recordHoldsTypeAndEntityId() {
        var event = new KernelEventConsumer.KernelBusinessEvent(
                "ORGANIZATION_SUSPENDED",
                "5e69f5c5-1f03-41cb-a4a3-d59188f73323",
                java.util.Map.of("reason", "test"));

        assertEquals("ORGANIZATION_SUSPENDED", event.type());
        assertTrue(event.entityId().contains("5e69f5c5"));
        assertEquals("test", event.payload().get("reason"));
    }

    @Test
    void mapsLegacyKernelShape() {
        String json = "{\"type\":\"RESOURCE_STATUS_CHANGED\",\"entityId\":\"abc\",\"payload\":{\"status\":\"BROKEN\"}}";
        KernelEventConsumer.KernelBusinessEvent event =
                KernelEventConsumer.toKernelEvent(EventCodec.decode(json, new RecordHeaders()));
        assertEquals("RESOURCE_STATUS_CHANGED", event.type());
        assertEquals("abc", event.entityId());
        assertEquals("BROKEN", event.payload().get("status"));
    }

    @Test
    void mapsV1Envelope() {
        String json = "{\"eventId\":\"" + UUID.randomUUID() + "\",\"eventType\":\"core.resource.status-changed\","
                + "\"eventVersion\":1,\"occurredAt\":\"2026-11-06T08:00:00Z\",\"source\":\"core\","
                + "\"payload\":{\"entityId\":\"abc\",\"status\":\"AVAILABLE\"}}";
        IncomingEvent decoded = EventCodec.decode(json, new RecordHeaders());
        KernelEventConsumer.KernelBusinessEvent event = KernelEventConsumer.toKernelEvent(decoded);
        assertEquals("RESOURCE_STATUS_CHANGED", event.type());
        assertEquals("abc", event.entityId());
        assertEquals("AVAILABLE", event.payload().get("status"));
    }

    @Test
    void v1EnvelopeReachesHandler() {
        UUID resourceId = UUID.randomUUID();
        when(vehicles.findByKernelResourceId(resourceId)).thenReturn(Mono.empty());
        consumer.onKernelRecord(raw("{\"eventId\":\"" + UUID.randomUUID() + "\",\"eventType\":\"core.resource.status-changed\","
                + "\"eventVersion\":1,\"occurredAt\":\"2026-11-06T08:00:00Z\",\"source\":\"core\","
                + "\"payload\":{\"entityId\":\"" + resourceId + "\",\"status\":\"AVAILABLE\"}}"));
        verify(vehicles).findByKernelResourceId(resourceId);
    }

    @Test
    void unsupportedVersionAndGarbageAreSkipped() {
        assertDoesNotThrow(() -> consumer.onKernelRecord(raw(
                "{\"eventType\":\"core.resource.status-changed\",\"eventVersion\":3,"
                        + "\"payload\":{\"entityId\":\"" + UUID.randomUUID() + "\",\"status\":\"X\"}}")));
        assertDoesNotThrow(() -> consumer.onKernelRecord(raw("<xml/>")));
        verify(vehicles, never()).findByKernelResourceId(any());
    }
}
