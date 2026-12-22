package com.yowyob.fleet.infrastructure.adapters.inbound.messaging;

import com.yowyob.fleet.application.service.integration.IntegrationEventRecorder;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DriverR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.FleetR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.VehicleLocalR2dbcRepository;
import tools.jackson.databind.JsonNode;
import com.yowyob.fleet.infrastructure.messaging.ConsumedEvents;
import com.yowyob.fleet.infrastructure.messaging.EventCodec;
import com.yowyob.fleet.infrastructure.messaging.EventTypes;
import com.yowyob.fleet.infrastructure.messaging.IncomingEvent;
import lombok.RequiredArgsConstructor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/**
 * Consommateur des événements métier du Kernel RT-Comops (topic iwm.events.business).
 * Met à jour les projections locales FleetMan.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "application.kafka.kernel-events.enabled", havingValue = "true")
public class KernelEventConsumer {

    private final FleetR2dbcRepository fleetRepository;
    private final VehicleLocalR2dbcRepository vehicleRepository;
    private final DriverR2dbcRepository driverRepository;
    private final UserLocalR2dbcRepository userRepository;
    /** Événements des applications clientes : statut du véhicule changé par le Kernel. */
    private final IntegrationEventRecorder events;

    /** Highest major version of the Kernel events this consumer understands. */
    static final int MAX_SUPPORTED_VERSION = EventTypes.CORE_EVENTS_VERSION;

    /**
     * Receives raw JSON. Accepts the legacy Kernel shape {@code {type, entityId, payload}} and v1 envelopes
     * whose payload carries {@code entityId} (plus event-specific fields such as {@code status}).
     * Never throws: bad records are logged and skipped. Handlers only set a state, so redelivery is harmless.
     */
    @KafkaListener(
            topics = "${application.kafka.topics.kernel-events:iwm.events.business}",
            groupId = "${spring.kafka.consumer.group-id:fleet-management-group}",
            properties = ConsumedEvents.STRING_VALUE_DESERIALIZER)
    public void onKernelRecord(ConsumerRecord<String, String> record) {
        ConsumedEvents.accept(record, MAX_SUPPORTED_VERSION, log)
                .map(KernelEventConsumer::toKernelEvent)
                .ifPresent(this::onKernelEvent);
    }

    /** Maps a decoded record (legacy or envelope) to the internal Kernel event view. */
    @SuppressWarnings("unchecked")
    static KernelBusinessEvent toKernelEvent(IncomingEvent event) {
        JsonNode body = event.payload();
        if (event.legacy()) {
            String type = event.eventType() != null ? event.eventType() : text(body, "type");
            JsonNode inner = body.get("payload");
            Map<String, Object> data = inner != null && inner.isObject()
                    ? EventCodec.objectMapper().convertValue(inner, Map.class) : null;
            return new KernelBusinessEvent(normalizeType(type), text(body, "entityId"), data);
        }
        Map<String, Object> data = body != null && body.isObject()
                ? EventCodec.objectMapper().convertValue(body, Map.class) : null;
        return new KernelBusinessEvent(normalizeType(event.eventType()), text(body, "entityId"), data);
    }

    /** Accepts both the legacy upper-case Kernel names and the dotted v1 names. */
    static String normalizeType(String type) {
        if (type == null) return null;
        return switch (type) {
            case EventTypes.CORE_ORGANIZATION_SUSPENDED -> "ORGANIZATION_SUSPENDED";
            case EventTypes.CORE_RESOURCE_STATUS_CHANGED -> "RESOURCE_STATUS_CHANGED";
            case EventTypes.CORE_ACTOR_DEACTIVATED -> "ACTOR_DEACTIVATED";
            default -> type;
        };
    }

    private static String text(JsonNode node, String field) {
        if (node == null) return null;
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    public void onKernelEvent(KernelBusinessEvent event) {
        if (event == null || event.type() == null) {
            return;
        }
        log.debug("📥 [KERNEL EVENT] type={}, entityId={}", event.type(), event.entityId());
        switch (event.type()) {
            case "ORGANIZATION_SUSPENDED" -> handleOrganizationSuspended(event.entityId());
            case "RESOURCE_STATUS_CHANGED" -> handleResourceStatusChanged(event.entityId(), event.payload());
            case "ACTOR_DEACTIVATED" -> handleActorDeactivated(event.entityId());
            default -> log.trace("Événement Kernel ignoré : {}", event.type());
        }
    }

    private void handleOrganizationSuspended(String orgIdStr) {
        try {
            UUID orgId = UUID.fromString(orgIdStr);
            // Depuis 088 une organisation = une entreprise : toutes ses flottes sont concernées.
            fleetRepository.findAllByKernelOrganizationId(orgId)
                    .map(fleet -> fleet.getManagerId())
                    .filter(java.util.Objects::nonNull)
                    .distinct()
                    .concatMap(managerId -> userRepository.findById(managerId)
                            .flatMap(user -> {
                                user.setActive(false);
                                return userRepository.save(user);
                            }))
                    .count()
                    .doOnSuccess(n -> {
                        // Zero when nothing local matches the Kernel id: nothing was updated.
                        if (n != null && n > 0) log.info("⛔ Organisation Kernel {} suspendue : {} gestionnaire(s) désactivé(s)", orgId, n);
                        else log.debug("Kernel event ignored: no local record for {}", orgId);
                    })
                    .subscribe();
        } catch (Exception e) {
            log.warn("ORGANIZATION_SUSPENDED ignoré : {}", e.getMessage());
        }
    }

    private void handleResourceStatusChanged(String resourceIdStr, Map<String, Object> payload) {
        if (payload == null) return;
        String newStatus = payload.get("status") != null ? payload.get("status").toString() : null;
        if (newStatus == null) return;
        try {
            UUID resourceId = UUID.fromString(resourceIdStr);
            vehicleRepository.findByKernelResourceId(resourceId)
                    .flatMap(vehicle -> {
                        String before = vehicle.getStatus();
                        vehicle.setStatus(newStatus);
                        return vehicleRepository.save(vehicle)
                                .flatMap(saved -> events.vehicleStatusChanged(saved.getId(), before, newStatus, "kernel")
                                        .thenReturn(saved));
                    })
                    .doOnSuccess(v -> {
                        // Empty when nothing local matches the Kernel id: nothing was updated.
                        if (v != null) log.info("🔄 Statut véhicule {} mis à jour → {}", resourceId, newStatus);
                        else log.debug("Kernel event ignored: no local record for {}", resourceId);
                    })
                    .subscribe();
        } catch (Exception e) {
            log.warn("RESOURCE_STATUS_CHANGED ignoré : {}", e.getMessage());
        }
    }

    private void handleActorDeactivated(String actorIdStr) {
        try {
            UUID actorId = UUID.fromString(actorIdStr);
            driverRepository.findByKernelActorId(actorId)
                    .flatMap(driver -> userRepository.findById(driver.getUserId())
                            .flatMap(user -> {
                                user.setActive(false);
                                return userRepository.save(user);
                            }))
                    .doOnSuccess(u -> {
                        // Empty when nothing local matches the Kernel id: nothing was updated.
                        if (u != null) log.info("⛔ Acteur Kernel {} désactivé : compte conducteur suspendu", actorId);
                        else log.debug("Kernel event ignored: no local record for {}", actorId);
                    })
                    .subscribe();
        } catch (Exception e) {
            log.warn("ACTOR_DEACTIVATED ignoré : {}", e.getMessage());
        }
    }

    public record KernelBusinessEvent(String type, String entityId, Map<String, Object> payload) {}
}
