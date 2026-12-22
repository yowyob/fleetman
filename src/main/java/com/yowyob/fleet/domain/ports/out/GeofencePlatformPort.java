package com.yowyob.fleet.domain.ports.out;

import com.yowyob.fleet.domain.model.GeofenceAlert;
import com.yowyob.fleet.domain.model.GeofenceZonePlan;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * API Geofence (plateforme) : un véhicule suivi = un objet distant créé depuis le template
 * « véhicule » de FleetMan, avec un paramètre position GPS et un paramètre vitesse.
 */
public interface GeofencePlatformPort {

    /** Objet distant créé pour un véhicule ; {@code deviceKey} n'autorise que l'envoi de mesures. */
    record EnrolledObject(String objectId, String deviceKey, String gpsParameterId, String speedParameterId) {}

    /** Faux si la clé plateforme n'est pas configurée : FleetMan fonctionne alors sans Geofence. */
    boolean enabled();

    /** Identifiant transmis à Geofence (identifiantUtilisateur), préfixé par l'environnement. */
    String externalIdFor(UUID vehicleId);

    /** Véhicule correspondant à un identifiant externe de cet environnement, sinon vide. */
    Optional<UUID> vehicleIdFrom(String externalId);

    /** Nom du paramètre vitesse (sert à reconnaître une alerte de vitesse). */
    String speedParameterName();

    Mono<EnrolledObject> enroll(String externalId, String name);

    /** Remplace toutes les zones du paramètre position de l'objet. */
    Mono<Void> applyZones(String objectId, String gpsParameterId, GeofenceZonePlan plan);

    Mono<Void> sendPosition(EnrolledObject target, double lat, double lng, Double speedKmh, Instant at);

    Mono<Void> deleteObject(String objectId);

    /** Alertes les plus récentes de la plateforme (page 1 = les plus récentes). */
    Flux<GeofenceAlert.Remote> recentAlerts(int page, int size);
}
