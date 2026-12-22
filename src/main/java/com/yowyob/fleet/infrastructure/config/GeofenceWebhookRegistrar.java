package com.yowyob.fleet.infrastructure.config;

import com.yowyob.fleet.infrastructure.adapters.inbound.rest.GeofenceWebhookController;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.GeofencePlatformAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Au démarrage, en mode webhook (GEOFENCE_ALERT_MODE = webhook ou both), déclare à Geofence l'URL
 * publique de FleetMan (GEOFENCE_WEBHOOK_PUBLIC_URL + {@value GeofenceWebhookController#PATH}) et le
 * secret de signature. Sans URL publique ou sans secret, rien n'est modifié.
 */
@Slf4j
@Component
public class GeofenceWebhookRegistrar {

    private final GeofencePlatformAdapter platform;
    private final String mode;
    private final String publicUrl;
    private final String secret;

    public GeofenceWebhookRegistrar(GeofencePlatformAdapter platform,
                                    @Value("${application.geofence-platform.alert-mode:poll}") String mode,
                                    @Value("${application.geofence-platform.webhook-public-url:}") String publicUrl,
                                    @Value("${application.geofence-platform.webhook-secret:}") String secret) {
        this.platform = platform;
        this.mode = mode == null ? "poll" : mode.trim().toLowerCase();
        this.publicUrl = publicUrl == null ? "" : publicUrl.trim();
        this.secret = secret == null ? "" : secret.trim();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void register() {
        if (!platform.enabled() || !(mode.equals("webhook") || mode.equals("both"))) return;
        if (publicUrl.isEmpty() || secret.isEmpty()) {
            log.warn("Geofence : mode webhook sans GEOFENCE_WEBHOOK_PUBLIC_URL ou GEOFENCE_WEBHOOK_SECRET, webhook non déclaré.");
            return;
        }
        String url = publicUrl.replaceAll("/+$", "") + GeofenceWebhookController.PATH;
        platform.configureWebhook(url, secret).subscribe(
                v -> {},
                e -> log.warn("Geofence : webhook non déclaré : {}", e.getMessage()),
                () -> log.info("Geofence : webhook déclaré ({})", url));
    }
}
