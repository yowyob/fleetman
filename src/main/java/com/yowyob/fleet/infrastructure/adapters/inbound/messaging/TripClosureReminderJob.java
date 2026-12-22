package com.yowyob.fleet.infrastructure.adapters.inbound.messaging;

import com.yowyob.fleet.application.service.TripClosureService;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** Toutes les 30 minutes : rappel au gestionnaire d'un retour déclaré non validé depuis 24 h (une fois par trajet). */
@Slf4j
@Component
@RequiredArgsConstructor
public class TripClosureReminderJob {

    private final TripClosureService closure;

    @Scheduled(fixedDelay = 1_800_000, initialDelay = 600_000)
    public void run() {
        closure.remindPendingValidations(LocalDateTime.now())
            .doOnNext(n -> {
                if (n > 0) log.info("{} rappel(s) de retour à valider envoyé(s)", n);
            })
            .onErrorResume(e -> {
                log.warn("Rappels des retours à valider ignorés : {}", e.getMessage());
                return Mono.empty();
            })
            .subscribe();
    }
}
