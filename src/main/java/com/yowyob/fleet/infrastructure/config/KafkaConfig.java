package com.yowyob.fleet.infrastructure.config;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import com.yowyob.fleet.infrastructure.messaging.EventCodec;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.serializer.JacksonJsonSerializer;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Producer used to publish operation events.
 *
 * Spring Kafka 4 removed the reactor-kafka based ReactiveKafkaProducerTemplate; the
 * KafkaTemplate future-based API is wrapped in Mono by the adapters instead. The bean
 * name stays explicit so it does not clash with Boot's auto-configured "kafkaTemplate".
 *
 * <p>Wire format (docs/events.md): the value is serialized with the shared {@link EventCodec}
 * mapper (ISO-8601 dates) and without the Spring {@code __TypeId__} header, because Java class
 * names are not a contract between systems.
 */
@Configuration
public class KafkaConfig {

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    @Value("${application.kafka.publish-timeout:5s}")
    private Duration publishTimeout;

    @Bean
    public KafkaTemplate<String, Object> operationEventKafkaTemplate() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        // send() blocks while it waits for cluster metadata (60 s by default). Bound it by the
        // publish timeout so an unreachable broker cannot hold a thread for a minute per event.
        long maxBlockMs = Math.max(1L, publishTimeout.toMillis());
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, maxBlockMs);

        JacksonJsonSerializer<Object> valueSerializer =
                new JacksonJsonSerializer<>(EventCodec.objectMapper()).noTypeInfo();

        return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(
                props, new StringSerializer(), valueSerializer));
    }
}
