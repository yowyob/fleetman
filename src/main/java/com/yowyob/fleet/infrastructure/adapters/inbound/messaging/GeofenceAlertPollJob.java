package com.yowyob.fleet.infrastructure.adapters.inbound.messaging;

import com.yowyob.fleet.domain.model.GeofenceAlert;
import com.yowyob.fleet.domain.ports.in.GeofenceAlertsUseCase;
import com.yowyob.fleet.domain.ports.out.GeofencePlatformPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lecture périodique des alertes Geofence (GET /v1/alertes), pour un serveur que Geofence ne peut pas
 * joindre (développement local, pas d'URL publique) ou en filet de sécurité du webhook
 * (GEOFENCE_ALERT_MODE = poll ou both). Les alertes déjà enregistrées sont ignorées ; la lecture
 * s'arrête à la première page qui ne contient rien de nouveau (au plus {@link #MAX_PAGES} pages).
 */
@Component
public class GeofenceAlertPollJob {

    private static final Logger log = LoggerFactory.getLogger(GeofenceAlertPollJob.class);
    static final int PAGE_SIZE = 50;
    static final int MAX_PAGES = 5;

    private final GeofencePlatformPort platform;
    private final GeofenceAlertsUseCase alerts;
    private final boolean polling;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public GeofenceAlertPollJob(GeofencePlatformPort platform, GeofenceAlertsUseCase alerts,
                                @Value("${application.geofence-platform.alert-mode:poll}") String mode) {
        this.platform = platform;
        this.alerts = alerts;
        this.polling = mode != null && (mode.equalsIgnoreCase("poll") || mode.equalsIgnoreCase("both"));
    }

    @Scheduled(fixedDelayString = "${application.geofence-platform.poll-delay-ms:30000}", initialDelay = 20_000)
    public void run() {
        if (!polling || !platform.enabled() || !running.compareAndSet(false, true)) return;
        poll().doFinally(s -> running.set(false)).subscribe();
    }

    Mono<Long> poll() {
        return page(1)
                .doOnNext(n -> {
                    if (n > 0) log.info("Geofence : {} nouvelle(s) alerte(s)", n);
                })
                .onErrorResume(e -> {
                    log.warn("Geofence : lecture des alertes impossible : {}", e.getMessage());
                    return Mono.just(0L);
                });
    }

    private Mono<Long> page(int n) {
        return platform.recentAlerts(n, PAGE_SIZE)
                .collectList()
                .flatMap(list -> Flux.fromIterable(list)
                        .concatMap(this::ingest)
                        .filter(Boolean::booleanValue)
                        .count()
                        .flatMap(stored -> stored > 0 && list.size() == PAGE_SIZE && n < MAX_PAGES
                                ? page(n + 1).map(more -> stored + more)
                                : Mono.just(stored)));
    }

    private Mono<Boolean> ingest(GeofenceAlert.Remote remote) {
        return alerts.ingest(remote).onErrorResume(e -> {
            log.warn("Geofence : alerte {} ignorée : {}", remote.remoteAlertId(), e.getMessage());
            return Mono.just(false);
        });
    }
}
