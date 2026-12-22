package com.yowyob.fleet.infrastructure.config;

import com.yowyob.fleet.domain.ports.out.OperationEventPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.messaging.FakeOperationEventAdapter;
import com.yowyob.fleet.infrastructure.adapters.outbound.messaging.KafkaOperationEventAdapter;
import com.yowyob.fleet.infrastructure.messaging.VersionedEventPublisher;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Duration;

@Configuration
public class OperationEventConfig {

    @Bean
    @Primary
    @ConditionalOnProperty(name = "application.kafka.mode", havingValue = "fake", matchIfMissing = true)
    public OperationEventPort fakeOperationEventPort() {
        return new FakeOperationEventAdapter();
    }

    @Bean
    @ConditionalOnProperty(name = "application.kafka.mode", havingValue = "real")
    public VersionedEventPublisher versionedEventPublisher(
            @Qualifier("operationEventKafkaTemplate") KafkaTemplate<String, Object> kafkaProducer,
            @Value("${application.kafka.publish-timeout:5s}") Duration publishTimeout
    ) {
        return new VersionedEventPublisher(kafkaProducer, publishTimeout);
    }

    @Bean
    @ConditionalOnProperty(
            name = "application.kafka.mode",
            havingValue = "real",
            matchIfMissing = false
    )
    public OperationEventPort kafkaOperationEventPort(
            VersionedEventPublisher publisher,
            @Value("${application.kafka.topics.operation-events:operation-events-topic}") String operationEventsTopic
    ) {
        return new KafkaOperationEventAdapter(publisher, operationEventsTopic);
    }
}
