package com.yowyob.fleet.infrastructure.adapters.inbound.messaging;

import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * API d'intégration : chaque minute, une demande d'affectation que le gestionnaire n'a pas tranchée avant
 * son échéance devient EXPIRED et la décision est publiée (fleet.assignment-request.decided). Sans risque
 * avec plusieurs instances : l'UPDATE conditionnel n'attribue chaque demande qu'à une seule.
 */
@Component
@RequiredArgsConstructor
public class AssignmentRequestExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(AssignmentRequestExpiryJob.class);

    private final AssignmentRequestClientService requests;

    @Scheduled(fixedDelayString = "${application.integration.assignment-expiry-delay-ms:60000}", initialDelay = 30_000)
    public void run() {
        expire().subscribe();
    }

    Mono<Long> expire() {
        return requests.expireDue()
                .doOnNext(n -> {
                    if (n > 0) log.info("⏱️ {} demande(s) d'affectation expirée(s)", n);
                })
                .onErrorResume(e -> {
                    log.warn("Expiration des demandes d'affectation ignorée : {}", e.getMessage());
                    return Mono.just(0L);
                });
    }
}
