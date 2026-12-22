package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.AppNotifier.Level;
import com.yowyob.fleet.domain.model.TripChecklistRules;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripChecklistEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Notifications in-app de la check-list avant départ (jamais d'e-mail ni de SMS).
 * Gestionnaire : check-list soumise avec défauts (mineurs : information ; grave : décision attendue).
 * Chauffeur : décision sur un défaut grave, départ sans check-list accordé.
 */
@Service
@RequiredArgsConstructor
public class TripChecklistNotifier {

    public static final String CHECKLIST_MINOR_DEFECTS = "CHECKLIST_MINOR_DEFECTS";
    public static final String CHECKLIST_MAJOR_DEFECT = "CHECKLIST_MAJOR_DEFECT";
    public static final String CHECKLIST_DECIDED = "CHECKLIST_DECIDED";
    public static final String CHECKLIST_WAIVED = "CHECKLIST_WAIVED";

    private final AppNotifier notifier;

    /** Soumission : le gestionnaire n'est prévenu que s'il y a au moins un défaut. */
    public Mono<Void> submitted(TripEntity trip, TripChecklistEntity checklist, List<String> defects, UUID actorId) {
        String list = String.join(", ", defects);
        if (TripChecklistRules.RESULT_MAJOR.equals(checklist.getResult())) {
            return notifier.toFleetManager(trip.getFleetId(), actorId, "Défaut grave à la check-list",
                    "Trajet " + code(trip) + " : défaut grave signalé avant le départ (" + list
                            + "). Le départ est bloqué jusqu'à votre décision : autoriser le départ ou immobiliser le véhicule.",
                    Level.WARNING, CHECKLIST_MAJOR_DEFECT, refs(trip));
        }
        if (TripChecklistRules.RESULT_MINOR.equals(checklist.getResult())) {
            return notifier.toFleetManager(trip.getFleetId(), actorId, "Défauts mineurs à la check-list",
                    "Trajet " + code(trip) + " : défauts mineurs signalés avant le départ (" + list + "). Le départ reste possible.",
                    Level.INFO, CHECKLIST_MINOR_DEFECTS, refs(trip));
        }
        return Mono.empty();
    }

    public Mono<Void> decided(TripEntity trip, String decision, String reason, UUID actorId) {
        boolean authorized = TripChecklistRules.AUTHORIZED.equals(decision);
        String message = authorized
                ? "Trajet " + code(trip) + " : malgré le défaut grave signalé, le gestionnaire autorise le départ. Motif : " + reason + "."
                : "Trajet " + code(trip) + " : le véhicule est immobilisé à la suite de la check-list. Motif : " + reason
                        + ". Un autre véhicule vous sera attribué.";
        return notifier.toUser(trip.getDriverId(), actorId,
                authorized ? "Départ autorisé" : "Véhicule immobilisé", message,
                authorized ? Level.SUCCESS : Level.WARNING, CHECKLIST_DECIDED, refs(trip));
    }

    public Mono<Void> waived(TripEntity trip, String reason, UUID actorId) {
        return notifier.toUser(trip.getDriverId(), actorId, "Départ sans check-list",
                "Trajet " + code(trip) + " : le gestionnaire autorise le départ sans check-list. Motif : " + reason + ".",
                Level.INFO, CHECKLIST_WAIVED, refs(trip));
    }

    private static Map<String, Object> refs(TripEntity trip) {
        return AppNotifier.refs("tripId", trip.getId());
    }

    private static String code(TripEntity trip) {
        return trip.getTripCode() != null ? trip.getTripCode() : "";
    }
}
