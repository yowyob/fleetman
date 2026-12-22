package com.yowyob.fleet.infrastructure.config;

import com.yowyob.fleet.infrastructure.messaging.EventEnvelope;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.Serializer;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Wire-format guarantees of the operation event producer (docs/events.md). */
class KafkaConfigTest {

    private static KafkaTemplate<String, Object> template(Duration publishTimeout) {
        KafkaConfig config = new KafkaConfig();
        ReflectionTestUtils.setField(config, "bootstrapServers", "localhost:9092");
        ReflectionTestUtils.setField(config, "publishTimeout", publishTimeout);
        return config.operationEventKafkaTemplate();
    }

    @Test
    void valueSerializerWritesIsoDatesAndNoSpringTypeHeader() {
        DefaultKafkaProducerFactory<String, Object> factory =
                (DefaultKafkaProducerFactory<String, Object>) template(Duration.ofSeconds(5)).getProducerFactory();
        Serializer<Object> serializer = factory.getValueSerializer();
        EventEnvelope<Map<String, String>> envelope = new EventEnvelope<>(UUID.randomUUID(), "fleet.test", 1,
                Instant.parse("2026-11-06T08:30:00Z"), "fleetman", null, null, Map.of("k", "v"));
        RecordHeaders headers = new RecordHeaders();

        String json = new String(serializer.serialize("topic", headers, envelope), StandardCharsets.UTF_8);

        assertThat(headers.toArray()).isEmpty();
        assertThat(json).contains("\"occurredAt\":\"2026-11-06T08:30:00Z\"")
                .contains("\"eventVersion\":1")
                .doesNotContain("tenantId");
    }

    @Test
    void blockingPartOfSendIsBoundedByThePublishTimeout() {
        Map<String, Object> props = template(Duration.ofSeconds(3)).getProducerFactory().getConfigurationProperties();

        assertThat(props).containsEntry(ProducerConfig.MAX_BLOCK_MS_CONFIG, 3000L);
    }
}
