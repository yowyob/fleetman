package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.domain.exception.GeofenceException;
import com.yowyob.fleet.domain.model.GeofenceAlert;
import com.yowyob.fleet.domain.ports.in.GeofenceAlertsUseCase;
import io.swagger.v3.oas.annotations.Hidden;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Map;

/**
 * Webhook de l'API Geofence : alertes poussées en temps réel. Route publique, authentifiée par la
 * signature HMAC-SHA256 du corps ({@code X-Geofence-Signature: sha256=<hex>}) avec
 * GEOFENCE_WEBHOOK_SECRET. Réponse immédiate ; une alerte déjà reçue n'est pas dupliquée.
 */
@Slf4j
@Hidden
@RestController
public class GeofenceWebhookController {

    public static final String PATH = "/api/v1/public/webhooks/geofence";

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final GeofenceAlertsUseCase alerts;
    private final byte[] secret;

    public GeofenceWebhookController(GeofenceAlertsUseCase alerts,
                                     @Value("${application.geofence-platform.webhook-secret:}") String secret) {
        this.alerts = alerts;
        this.secret = secret == null || secret.isBlank() ? null : secret.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping(PATH)
    public Mono<ResponseEntity<Map<String, Object>>> receive(
            @RequestBody(required = false) String body,
            @RequestHeader(value = "X-Geofence-Signature", required = false) String signature,
            @RequestHeader(value = "X-Geofence-Event", required = false) String event) {
        if (secret == null) {
            return Mono.just(ResponseEntity.status(503).body(Map.of("received", false, "reason", "webhook non configuré")));
        }
        String raw = body == null ? "" : body;
        if (!validSignature(raw, signature)) {
            return Mono.error(GeofenceException.badSignature());
        }
        if (event != null && !"alert.raised".equals(event)) {
            return Mono.just(ResponseEntity.ok(Map.of("received", true, "ignored", event)));
        }
        GeofenceAlert.Remote remote;
        try {
            remote = parse(JSON.readValue(raw, Map.class));
        } catch (RuntimeException e) {
            log.warn("Geofence : webhook illisible : {}", e.getMessage());
            return Mono.just(ResponseEntity.badRequest().body(Map.of("received", false)));
        }
        return alerts.ingest(remote)
                .map(stored -> ResponseEntity.ok(Map.<String, Object>of("received", true, "stored", stored)))
                .onErrorResume(e -> {
                    log.error("Geofence : alerte {} non enregistrée : {}", remote.remoteAlertId(), e.getMessage());
                    // 500 : Geofence relancera l'envoi.
                    return Mono.just(ResponseEntity.internalServerError().body(Map.of("received", false)));
                });
    }

    boolean validSignature(String raw, String header) {
        if (header == null || !header.startsWith("sha256=")) return false;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] expected = HexFormat.of().formatHex(mac.doFinal(raw.getBytes(StandardCharsets.UTF_8)))
                    .getBytes(StandardCharsets.US_ASCII);
            byte[] given = header.substring("sha256=".length()).toLowerCase().getBytes(StandardCharsets.US_ASCII);
            return MessageDigest.isEqual(expected, given);
        } catch (Exception e) {
            return false;
        }
    }

    static GeofenceAlert.Remote parse(Map<?, ?> b) {
        Object param = b.get("parametre");
        String paramName = param instanceof Map<?, ?> p ? str(p.get("nom")) : str(param);
        String paramType = param instanceof Map<?, ?> p ? str(p.get("type")) : null;
        return new GeofenceAlert.Remote(
                str(b.get("alertId")),
                str(b.get("objetId")),
                str(b.get("identifiantUtilisateur")),
                str(b.get("typeRegle")),
                paramName,
                paramType,
                str(b.get("severite")),
                str(b.get("message")),
                str(b.get("valeurDeclenchante")),
                instant(b.get("createdAt")));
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
}
