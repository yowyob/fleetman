package com.yowyob.fleet.infrastructure.adapters.inbound.messaging;

import com.yowyob.fleet.domain.model.Notification;
import com.yowyob.fleet.domain.ports.out.NotificationHistoryRepositoryPort;
import com.yowyob.fleet.domain.ports.out.OperationEventPort;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.NotificationType;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.SendNotificationRequest;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.NotificationApiClient;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.yowyob.fleet.infrastructure.messaging.ConsumedEvents;
import com.yowyob.fleet.infrastructure.messaging.EventCodec;
import com.yowyob.fleet.infrastructure.messaging.EventTypes;
import com.yowyob.fleet.infrastructure.messaging.IncomingEvent;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Consumer Kafka pour les événements du module Opérations Terrain.
 * Écoute le topic `operation-events-topic` et :
 *   1. Persiste une notification in-app dans l'historique du Fleet Manager
 *   2. Envoie une notification push/email via le service de notification externe
 *
 * Actif uniquement si Kafka est configuré (désactivable via propriété).
 *
 * Versioning: see docs/events.md (envelope v1 + legacy unversioned payloads accepted).
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "spring.kafka.bootstrap-servers", matchIfMissing = false)
public class OperationEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(OperationEventConsumer.class);

    private final NotificationHistoryRepositoryPort notificationHistory;
    private final NotificationApiClient notificationApiClient;

    // IDs des templates de notification (définis dans application.yml)
    private static final int TEMPLATE_MAINTENANCE = 8;  // Template : Nouvelle maintenance déclarée
    private static final int TEMPLATE_INCIDENT     = 9;  // Template : Incident signalé
    private static final int TEMPLATE_INCIDENT_CRITICAL = 10; // Template : Incident CRITIQUE

    // ── Dispatch ─────────────────────────────────────────────────────────────

    /** Highest major version of the operation events this consumer understands. */
    static final int MAX_SUPPORTED_VERSION = 1;

    /**
     * Receives raw JSON and routes by event type / version. Accepts both v1 envelopes and the legacy
     * unversioned payloads (bare MaintenanceCreatedEvent / IncidentReportedEvent JSON, typed by the
     * Spring __TypeId__ header or recognised by their id field). Never throws: bad records are logged and skipped.
     */
    @KafkaListener(
        topics = "${application.kafka.topics.operation-events:operation-events-topic}",
        groupId = "${spring.kafka.consumer.group-id}",
        containerFactory = "kafkaListenerContainerFactory",
        properties = ConsumedEvents.STRING_VALUE_DESERIALIZER
    )
    public void handleOperationEvent(ConsumerRecord<String, String> record) {
        ConsumedEvents.accept(record, MAX_SUPPORTED_VERSION, log).ifPresent(event -> {
            try {
                dispatch(event);
            } catch (EventCodec.MalformedEventException e) {
                log.warn("Skipping operation event {} at {}-{}@{}: {}", event.eventType(),
                        record.topic(), record.partition(), record.offset(), e.getMessage());
            }
        });
    }

    private void dispatch(IncomingEvent event) {
        String type = event.legacy() ? legacyType(event) : event.eventType();
        if (type == null) {
            log.debug("Événement opération non reconnu (legacy, type introuvable) : ignoré");
            return;
        }
        switch (type) {
            case EventTypes.MAINTENANCE_CREATED -> handleMaintenanceCreated(EventCodec.convertPayload(
                    event.payload(), OperationEventPort.MaintenanceCreatedEvent.class)).subscribe();
            case EventTypes.INCIDENT_REPORTED -> handleIncidentReported(EventCodec.convertPayload(
                    event.payload(), OperationEventPort.IncidentReportedEvent.class)).subscribe();
            default -> log.debug("Événement opération non reconnu : {} v{}", type, event.eventVersion());
        }
    }

    /** Infers the event type of a legacy unversioned payload. */
    private static String legacyType(IncomingEvent event) {
        if (event.eventType() != null) {
            return event.eventType();
        }
        String typeId = event.legacyTypeId();
        if (typeId != null) {
            if (typeId.endsWith("MaintenanceCreatedEvent")) return EventTypes.MAINTENANCE_CREATED;
            if (typeId.endsWith("IncidentReportedEvent")) return EventTypes.INCIDENT_REPORTED;
        }
        if (event.payload().hasNonNull("maintenanceId")) return EventTypes.MAINTENANCE_CREATED;
        if (event.payload().hasNonNull("incidentId")) return EventTypes.INCIDENT_REPORTED;
        return null;
    }

    // ── Handlers ─────────────────────────────────────────────────────────────

    private Mono<Void> handleMaintenanceCreated(OperationEventPort.MaintenanceCreatedEvent event) {
        log.info("📥 [OperationConsumer] MaintenanceCreated : vehicleId: {}, managerId: {}",
                event.vehicleId(), event.fleetManagerId());

        if (event.fleetManagerId() == null) {
            log.warn("⚠️ fleetManagerId absent dans MaintenanceCreatedEvent : notification ignorée");
            return Mono.empty();
        }

        // La notification in-app (centre de notifications, événement MAINTENANCE_REQUESTED /
        // MAINTENANCE_RECORDED…) est émise de façon synchrone par MaintenanceService via AppNotifier :
        // l'enregistrer aussi ici la doublait (et son champ data n'était pas du JSON). Seul le push reste.
        sendPushNotification(
                event.fleetManagerId(), TEMPLATE_MAINTENANCE,
                Map.of("subject",      event.subject(),
                       "vehicleReg",   event.vehicleRegistration() != null ? event.vehicleRegistration() : "")
        ).subscribe();

        return Mono.empty();
    }

    private Mono<Void> handleIncidentReported(OperationEventPort.IncidentReportedEvent event) {
        log.info("📥 [OperationConsumer] IncidentReported : type: {}, severity: {}, critical: {}",
                event.incidentType(), event.severity(), event.isCritical());

        if (event.fleetManagerId() == null) {
            log.warn("⚠️ fleetManagerId absent dans IncidentReportedEvent : notification ignorée");
            return Mono.empty();
        }

        String title   = event.isCritical()
                ? "Incident grave signalé"
                : "Incident signalé sur un véhicule";
        String message = String.format("Incident %s (%s) sur le véhicule %s.",
                event.incidentType(), event.severity(), event.vehicleRegistration());

        int templateId = event.isCritical() ? TEMPLATE_INCIDENT_CRITICAL : TEMPLATE_INCIDENT;
        log.debug("[OperationConsumer] {} : {}", title, message);

        // La notification in-app (INCIDENT_DECLARED, avec incidentId) est déjà écrite par IncidentService
        // via AppNotifier/IncidentNotifier au moment de la déclaration : la réécrire ici la doublerait
        // (et avec un champ data illisible). Le consumer ne fait plus que le push externe.
        return sendPushNotification(
                event.fleetManagerId(), templateId,
                Map.of("incidentType", event.incidentType(),
                       "severity",     event.severity(),
                       "vehicleReg",   event.vehicleRegistration() != null ? event.vehicleRegistration() : "")
        );
    }

    // ── Helpers privés ────────────────────────────────────────────────────────

    /**
     * Persiste une notification dans l'historique in-app du Fleet Manager.
     */
    private Mono<Void> saveInAppNotification(UUID userId, String title, String message,
                                              String type, Map<String, Object> data) {
        Notification notification = Notification.builder()
                .id(UUID.randomUUID())
                .userId(userId)
                .title(title)
                .message(message)
                .type(type)
                .isRead(false)
                .createdAt(LocalDateTime.now())
                .dataJson(data.toString())
                .build();
        return notificationHistory.save(notification)
                .doOnError(e -> log.error("❌ Échec sauvegarde notification in-app pour {}: {}",
                        userId, e.getMessage()))
                .onErrorResume(e -> Mono.empty());
    }

    /**
     * Envoie une notification push/email via le service externe.
     * Dégradé gracieux : un échec ne propage pas d'erreur.
     */
    private Mono<Void> sendPushNotification(UUID managerId, int templateId, Map<String, Object> data) {
        SendNotificationRequest request = SendNotificationRequest.builder()
                .notificationType(NotificationType.PUSH)
                .templateId(templateId)
                .to(List.of(managerId.toString()))
                .data(data)
                .build();

        return notificationApiClient.sendNotification(request)
                .doOnSuccess(r -> log.debug("✅ Notification push envoyée au manager {}", managerId))
                .doOnError(e -> log.warn("⚠️ Échec notification push pour {}: {}", managerId, e.getMessage()))
                .onErrorResume(e -> Mono.empty())
                .then();
    }
}
