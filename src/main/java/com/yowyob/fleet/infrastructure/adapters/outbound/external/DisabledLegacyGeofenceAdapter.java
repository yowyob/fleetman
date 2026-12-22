package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.model.GeofenceZone;
import com.yowyob.fleet.domain.model.Vehicle;
import com.yowyob.fleet.domain.ports.out.ExternalGeofencePort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Ancien moteur de géofencing (traefikdev …/geofence-service, hors service depuis décembre 2026) :
 * désactivé par défaut. Le géofencing passe désormais par l'API Geofence plateforme
 * ({@link GeofencePlatformAdapter}). Aucun appel réseau : les véhicules ne reçoivent plus
 * d'identifiant distant de l'ancien moteur, et les synchronisations qui en dépendent sont sautées.
 */
public class DisabledLegacyGeofenceAdapter implements ExternalGeofencePort {

    @Override public Mono<String> getSystemToken() { return Mono.just(""); }
    @Override public Mono<UUID> synchronizeZone(GeofenceZone zone) { return Mono.error(disabled()); }
    @Override public Mono<Void> updateRemoteZone(String type, UUID id, Map<String, Object> updates) { return Mono.error(disabled()); }
    @Override public Mono<Void> deleteRemoteZone(String type, UUID zoneId) { return Mono.empty(); }
    @Override public Mono<String> checkPointInZone(UUID zoneId, Double lat, Double lng) { return Mono.error(disabled()); }
    @Override public Mono<List<Map<String, Object>>> getZonesByOwner(UUID ownerId, String category) { return Mono.just(List.of()); }
    @Override public Mono<List<Map<String, Object>>> listRemoteZones(String category) { return Mono.just(List.of()); }
    @Override public Mono<Map<String, Object>> getRemoteZoneDetails(String type, UUID id) { return Mono.empty(); }
    @Override public Mono<Map<String, Object>> fetchRemoteAlerts(int page, int size) {
        return Mono.just(Map.of("content", List.of(), "totalElements", 0));
    }
    @Override public Flux<Map<String, Object>> getZonesByManager(UUID managerId, String category) { return Flux.empty(); }
    @Override public Mono<Void> registerVehicleAndAssignToZone(Vehicle vehicle, UUID zoneId, String zoneType) { return Mono.empty(); }
    @Override public Mono<String> registerRemoteVehicle(Vehicle vehicle) { return Mono.empty(); }
    @Override public Mono<Void> addVehicleToZone(String remoteVehicleId, UUID zoneId, String zoneType) { return Mono.empty(); }

    private static IllegalStateException disabled() {
        return new IllegalStateException("Ancien moteur de géofencing désactivé (voir GeofencePlatformAdapter).");
    }
}
