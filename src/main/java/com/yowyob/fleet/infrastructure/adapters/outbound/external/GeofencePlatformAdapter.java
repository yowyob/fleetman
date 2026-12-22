package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.exception.GeofenceException;
import com.yowyob.fleet.domain.model.FleetZone;
import com.yowyob.fleet.domain.model.GeofenceAlert;
import com.yowyob.fleet.domain.model.GeofenceZonePlan;
import com.yowyob.fleet.domain.ports.out.GeofencePlatformPort;
import io.netty.channel.ChannelOption;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Client de l'API Geofence (compte plateforme). Seules les fonctions vérifiées le 11/12/2026 sont
 * utilisées : template, instanciation (POST /v1/instances), zones du paramètre position, envoi de
 * mesures par lot, lecture des alertes, webhook. Authentification : clé plateforme gf_org_
 * (X-Platform-Api-Key) ; les mesures partent avec la clé du dispositif (X-Api-Key) de l'objet.
 *
 * <p>Le template « véhicule » est retrouvé par son nom, ou créé, au premier véhicule suivi. Il
 * compte 2 paramètres (Geofence plafonne à 3 par objet, P2) : position GPS et vitesse, avec une
 * règle de vitesse maximale. Changer la limite crée un nouveau template pour les nouveaux véhicules.
 */
@Slf4j
@Component
public class GeofencePlatformAdapter implements GeofencePlatformPort {

    static final String GPS_PARAMETER = "Position GPS";
    static final String SPEED_PARAMETER = "Vitesse";
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    private final WebClient client;
    private final String platformKey;
    private final String prefix;
    private final double speedLimitKmh;
    private final String templateName;
    private volatile String templateId;

    public GeofencePlatformAdapter(
            @Value("${application.geofence-platform.url:http://13.49.68.169/v1}") String baseUrl,
            @Value("${application.geofence-platform.platform-api-key:}") String platformKey,
            @Value("${application.geofence-platform.instance-prefix:fleetman-dev}") String prefix,
            @Value("${application.geofence-platform.speed-limit-kmh:90}") double speedLimitKmh) {
        this.platformKey = platformKey == null ? "" : platformKey.trim();
        this.prefix = prefix == null || prefix.isBlank() ? "fleetman" : prefix.trim();
        this.speedLimitKmh = speedLimitKmh;
        this.templateName = "FleetMan Véhicule v1 (" + format(speedLimitKmh) + " km/h)";
        HttpClient http = HttpClient.create()
                .responseTimeout(TIMEOUT)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000);
        this.client = WebClient.builder()
                .baseUrl(baseUrl)
                .clientConnector(new ReactorClientHttpConnector(http))
                .defaultHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .build();
        if (this.platformKey.isBlank()) {
            log.info("Geofence : GEOFENCE_PLATFORM_API_KEY absente, suivi des véhicules désactivé.");
        } else {
            log.info("Geofence : suivi activé ({}, préfixe « {} », template « {} »)", baseUrl, this.prefix, templateName);
        }
    }

    @Override
    public boolean enabled() {
        return !platformKey.isBlank();
    }

    @Override
    public String externalIdFor(UUID vehicleId) {
        return prefix + ":" + vehicleId;
    }

    @Override
    public Optional<UUID> vehicleIdFrom(String externalId) {
        if (externalId == null || !externalId.startsWith(prefix + ":")) return Optional.empty();
        try {
            return Optional.of(UUID.fromString(externalId.substring(prefix.length() + 1)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    @Override
    public String speedParameterName() {
        return SPEED_PARAMETER;
    }

    // ── Objets ────────────────────────────────────────────────────────────────

    @Override
    public Mono<EnrolledObject> enroll(String externalId, String name) {
        if (!enabled()) return Mono.error(GeofenceException.disabled());
        return instantiate(externalId, name)
                .onErrorResume(GeofenceRemoteError.class, e -> {
                    if (e.status == 409 && "OBJECT_ALREADY_EXISTS".equals(e.code)) {
                        // Objet resté sur Geofence (lien local perdu) : on le supprime et on recrée.
                        log.info("Geofence : objet existant pour {}, remplacé", externalId);
                        return deleteByExternalId(externalId).then(instantiate(externalId, name));
                    }
                    if (e.status == 404) {
                        templateId = null; // template supprimé sur Geofence : recréé au prochain essai
                        return instantiate(externalId, name);
                    }
                    return Mono.error(e);
                })
                .onErrorMap(GeofenceRemoteError.class, e -> GeofenceException.remoteFailure(e.getMessage()));
    }

    @SuppressWarnings("unchecked")
    private Mono<EnrolledObject> instantiate(String externalId, String name) {
        return template().flatMap(tpl -> platform(client.post().uri("/instances"))
                        .bodyValue(Map.of("typeObjetId", tpl, "nom", name, "identifiantUtilisateur", externalId))
                        .exchangeToMono(r -> body(r, Map.class)))
                .flatMap(res -> {
                    String objectId = str(res.get("objetId"));
                    Map<String, Object> device = (Map<String, Object>) res.getOrDefault("dispositif", Map.of());
                    String deviceKey = str(device.get("cleAPI"));
                    if (objectId == null || deviceKey == null) {
                        return Mono.error(new GeofenceRemoteError(502, null, "réponse d'instanciation incomplète"));
                    }
                    Map<String, String> params = new HashMap<>();
                    Object mobile = res.get("configurationMobile");
                    if (mobile instanceof Map<?, ?> m && m.get("capteursCatalogue") instanceof List<?> sensors) {
                        for (Object s : sensors) {
                            if (s instanceof Map<?, ?> sm) params.put(str(sm.get("parametreNom")), str(sm.get("parametreId")));
                        }
                    }
                    Mono<Map<String, String>> ids = params.containsKey(GPS_PARAMETER) ? Mono.just(params) : parameters(objectId);
                    return ids.flatMap(p -> p.get(GPS_PARAMETER) == null
                            ? Mono.error(new GeofenceRemoteError(502, null, "paramètre position absent de l'objet"))
                            : Mono.just(new EnrolledObject(objectId, deviceKey, p.get(GPS_PARAMETER), p.get(SPEED_PARAMETER))));
                });
    }

    @SuppressWarnings("unchecked")
    private Mono<Map<String, String>> parameters(String objectId) {
        return platform(client.get().uri("/objets/{id}/parametres", objectId))
                .exchangeToMono(r -> body(r, List.class))
                .map(list -> {
                    Map<String, String> out = new HashMap<>();
                    for (Object o : (List<Object>) list) {
                        if (o instanceof Map<?, ?> p) out.put(str(p.get("nom")), str(p.get("id")));
                    }
                    return out;
                });
    }

    @SuppressWarnings("unchecked")
    private Mono<Void> deleteByExternalId(String externalId) {
        return platform(client.get().uri(b -> b.path("/objets").queryParam("identifiantUtilisateur", externalId)
                        .queryParam("limite", 10).build()))
                .exchangeToMono(r -> body(r, Map.class))
                .flatMapMany(page -> Flux.fromIterable((List<Object>) page.getOrDefault("elements", List.of())))
                .filter(o -> o instanceof Map<?, ?> m && externalId.equals(str(m.get("identifiantUtilisateur"))))
                .flatMap(o -> deleteObject(str(((Map<String, Object>) o).get("id"))))
                .then();
    }

    @Override
    public Mono<Void> deleteObject(String objectId) {
        if (!enabled() || objectId == null) return Mono.empty();
        return platform(client.delete().uri("/objets/{id}", objectId))
                .exchangeToMono(r -> r.statusCode().is2xxSuccessful() || r.statusCode().value() == 404
                        ? r.releaseBody() : error(r).then())
                .onErrorMap(GeofenceRemoteError.class, e -> GeofenceException.remoteFailure(e.getMessage()));
    }

    // ── Zones ─────────────────────────────────────────────────────────────────

    @Override
    public Mono<Void> applyZones(String objectId, String gpsParameterId, GeofenceZonePlan plan) {
        if (!enabled()) return Mono.error(GeofenceException.disabled());
        List<Map<String, Object>> circles = new ArrayList<>();
        for (GeofenceZonePlan.Circle c : plan.circles()) {
            Map<String, Object> z = new LinkedHashMap<>();
            z.put("nom", c.name());
            z.put("centre", Map.of("type", "Point", "coordinates", List.of(c.centerLng(), c.centerLat())));
            z.put("rayonMetres", Math.round(c.radiusM())); // Geofence refuse un rayon décimal (« 800.0 »)
            z.put("regles", List.of(Map.of("type", rule(c.alertOn()))));
            circles.add(z);
        }
        List<Map<String, Object>> polygons = new ArrayList<>();
        for (GeofenceZonePlan.Polygon p : plan.polygons()) {
            List<List<Double>> ring = new ArrayList<>();
            for (FleetZone.LatLng v : p.vertices()) ring.add(List.of(v.lng(), v.lat()));
            if (!ring.isEmpty()) ring.add(ring.get(0)); // anneau fermé (GeoJSON)
            Map<String, Object> z = new LinkedHashMap<>();
            z.put("nom", p.name());
            z.put("polygone", Map.of("type", "Polygon", "coordinates", List.of(ring)));
            z.put("regles", List.of(Map.of("type", rule(p.alertOn()))));
            polygons.add(z);
        }
        Map<String, Object> body = Map.of("nom", GPS_PARAMETER,
                "configuration", Map.of("zonesCercle", circles, "zonesPolygone", polygons));
        return platform(client.put().uri("/objets/{o}/parametres/{p}", objectId, gpsParameterId))
                .bodyValue(body)
                .exchangeToMono(r -> r.statusCode().is2xxSuccessful() ? r.releaseBody() : error(r).then())
                .onErrorMap(GeofenceRemoteError.class, e -> GeofenceException.remoteFailure(e.getMessage()));
    }

    private static String rule(FleetZone.AlertOn alertOn) {
        return alertOn == FleetZone.AlertOn.ENTRY ? "ENTREE" : "SORTIE";
    }

    // ── Mesures ───────────────────────────────────────────────────────────────

    @Override
    @SuppressWarnings("unchecked")
    public Mono<Void> sendPosition(EnrolledObject target, double lat, double lng, Double speedKmh, Instant at) {
        if (!enabled()) return Mono.empty();
        String ts = (at != null ? at : Instant.now()).toString();
        List<Map<String, Object>> measures = new ArrayList<>();
        measures.add(Map.of("parametreId", target.gpsParameterId(), "valeur", Map.of("lat", lat, "lng", lng), "timestamp", ts));
        if (speedKmh != null && target.speedParameterId() != null) {
            measures.add(Map.of("parametreId", target.speedParameterId(), "valeur", speedKmh, "timestamp", ts));
        }
        return client.post().uri("/mesures/{o}/lot", target.objectId())
                .header("X-Api-Key", target.deviceKey())
                .bodyValue(Map.of("mesures", measures))
                .exchangeToMono(r -> body(r, Map.class))
                .flatMap(res -> {
                    Object failures = res.get("echecs");
                    if (failures instanceof List<?> l && !l.isEmpty()) {
                        return Mono.error(new GeofenceRemoteError(422, null, "mesures refusées : " + l));
                    }
                    return Mono.<Void>empty();
                })
                .onErrorMap(GeofenceRemoteError.class, e -> GeofenceException.remoteFailure(e.getMessage()));
    }

    // ── Alertes ───────────────────────────────────────────────────────────────

    @Override
    @SuppressWarnings("unchecked")
    public Flux<GeofenceAlert.Remote> recentAlerts(int page, int size) {
        if (!enabled()) return Flux.empty();
        return platform(client.get().uri(b -> b.path("/alertes").queryParam("page", page).queryParam("limite", size).build()))
                .exchangeToMono(r -> body(r, Map.class))
                .flatMapMany(res -> Flux.fromIterable((List<Object>) res.getOrDefault("elements", List.of())))
                .filter(o -> o instanceof Map)
                .map(o -> {
                    Map<String, Object> a = (Map<String, Object>) o;
                    return new GeofenceAlert.Remote(str(a.get("id")), str(a.get("objetId")), null, null,
                            str(a.get("parametreNom")), str(a.get("typeParametre")), str(a.get("severite")),
                            str(a.get("message")), str(a.get("valeurDeclenchement")), instant(a.get("declencheeAt")));
                })
                .onErrorMap(GeofenceRemoteError.class, e -> GeofenceException.remoteFailure(e.getMessage()));
    }

    /** Configure le webhook de la plateforme (URL publique de FleetMan et secret de signature). */
    public Mono<Void> configureWebhook(String url, String secret) {
        if (!enabled()) return Mono.empty();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("url", url);
        body.put("secret", secret);
        body.put("estActive", true);
        body.put("nombreTentativesMax", 3);
        body.put("alerteEmailApresEchec", false);
        return platform(client.patch().uri("/plateforme/webhook"))
                .bodyValue(body)
                .exchangeToMono(r -> r.statusCode().is2xxSuccessful() ? r.releaseBody() : error(r).then())
                .onErrorMap(GeofenceRemoteError.class, e -> GeofenceException.remoteFailure(e.getMessage()));
    }

    // ── Template ──────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Mono<String> template() {
        String cached = templateId;
        if (cached != null) return Mono.just(cached);
        return platform(client.get().uri("/plateforme/templates"))
                .exchangeToMono(r -> body(r, List.class))
                .flatMapMany(list -> Flux.fromIterable((List<Object>) list))
                .filter(t -> t instanceof Map<?, ?> m && templateName.equals(str(m.get("nom"))))
                .map(t -> str(((Map<String, Object>) t).get("id")))
                .next()
                .switchIfEmpty(Mono.defer(this::createTemplate))
                .doOnNext(id -> templateId = id);
    }

    @SuppressWarnings("unchecked")
    private Mono<String> createTemplate() {
        Map<String, Object> gps = Map.of("nom", GPS_PARAMETER, "type", "GEOSPATIAL");
        Map<String, Object> speed = Map.of("nom", SPEED_PARAMETER, "type", "NUMERIQUE", "unite", "km/h",
                "regles", List.of(Map.of("type", "SEUIL_SIMPLE", "direction", "max", "valeur", speedLimitKmh)));
        Map<String, Object> body = Map.of("nom", templateName,
                "description", "Véhicule suivi par FleetMan : position GPS et vitesse.",
                "typesParametres", List.of(gps, speed));
        return platform(client.post().uri("/plateforme/templates"))
                .bodyValue(body)
                .exchangeToMono(r -> body(r, Map.class))
                .map(t -> str(t.get("id")))
                .doOnNext(id -> log.info("Geofence : template « {} » créé ({})", templateName, id));
    }

    // ── HTTP ──────────────────────────────────────────────────────────────────

    private <S extends WebClient.RequestHeadersSpec<?>> S platform(S spec) {
        spec.header("X-Platform-Api-Key", platformKey);
        return spec;
    }

    private static <T> Mono<T> body(ClientResponse r, Class<T> type) {
        if (r.statusCode().is2xxSuccessful()) return r.bodyToMono(type);
        return error(r);
    }

    private static <T> Mono<T> error(ClientResponse r) {
        HttpStatusCode status = r.statusCode();
        return r.bodyToMono(Map.class)
                .onErrorResume(e -> Mono.empty())
                .defaultIfEmpty(Map.of())
                .flatMap(b -> Mono.error(new GeofenceRemoteError(status.value(), str(b.get("code")),
                        "HTTP " + status.value() + (b.get("message") != null ? " " + b.get("message") : ""))));
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    private static Instant instant(Object o) {
        if (o == null) return null;
        try {
            return OffsetDateTime.parse(o.toString()).toInstant();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String format(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    /** Erreur HTTP de Geofence (statut, code métier), avant conversion en {@link GeofenceException}. */
    static final class GeofenceRemoteError extends RuntimeException {
        final int status;
        final String code;

        GeofenceRemoteError(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }
}
