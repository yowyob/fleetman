package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.AppNotifier.Level;
import com.yowyob.fleet.domain.model.TripReturnRules.Signal;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * Notifications in-app de la clôture en deux temps (jamais d'e-mail ni de SMS) :
 * chauffeur → gestionnaire : retour déclaré (ou redéclaré) à valider, rappel après 24 h ;
 * gestionnaire → chauffeur : retour validé, corrigé puis validé, correction demandée.
 */
@Service
@RequiredArgsConstructor
public class TripClosureNotifier {

    public static final String RETURN_DECLARED = "TRIP_RETURN_DECLARED";
    public static final String RETURN_VALIDATED = "TRIP_RETURN_VALIDATED";
    public static final String RETURN_CORRECTED = "TRIP_RETURN_CORRECTED";
    public static final String RETURN_CORRECTION_REQUESTED = "TRIP_RETURN_CORRECTION_REQUESTED";
    public static final String RETURN_REMINDER = "TRIP_RETURN_REMINDER";

    private final AppNotifier notifier;

    public Mono<Void> declared(TripEntity trip, BigDecimal distanceKm, List<Signal> signals, boolean redeclared, UUID actorId) {
        String km = distanceKm != null ? " Distance : " + num(distanceKm) + " km." : "";
        String alerts = signals == null || signals.isEmpty() ? "" : " " + signals.size() + " point(s) à vérifier.";
        return notifier.toFleetManager(trip.getFleetId(), actorId,
                redeclared ? "Retour redéclaré à valider" : "Retour déclaré à valider",
                "Trajet " + code(trip) + " : le chauffeur a " + (redeclared ? "corrigé" : "déclaré")
                        + " son retour (relevés et photo du tableau de bord)." + km + alerts,
                signals == null || signals.isEmpty() ? Level.INFO : Level.WARNING, RETURN_DECLARED, refs(trip));
    }

    public Mono<Void> validated(TripEntity trip, boolean corrected, String reason, UUID actorId) {
        if (corrected) {
            return notifier.toUser(trip.getDriverId(), actorId, "Retour corrigé et validé",
                    "Trajet " + code(trip) + " : votre gestionnaire a corrigé puis validé votre retour."
                            + reasonPart(reason) + " Trajet terminé.",
                    Level.INFO, RETURN_CORRECTED, refs(trip));
        }
        return notifier.toUser(trip.getDriverId(), actorId, "Retour validé",
                "Trajet " + code(trip) + " : votre retour est validé, trajet terminé.",
                Level.SUCCESS, RETURN_VALIDATED, refs(trip));
    }

    public Mono<Void> correctionRequested(TripEntity trip, String reason, UUID actorId) {
        return notifier.toUser(trip.getDriverId(), actorId, "Correction du retour demandée",
                "Trajet " + code(trip) + " : votre gestionnaire demande de corriger votre déclaration de retour."
                        + reasonPart(reason) + " Ouvrez le trajet pour la redéclarer.",
                Level.WARNING, RETURN_CORRECTION_REQUESTED, refs(trip));
    }

    public Mono<Void> reminder(TripEntity trip) {
        return notifier.toFleetManager(trip.getFleetId(), null, "Retour en attente de validation",
                "Trajet " + code(trip) + " : le retour déclaré par le chauffeur attend votre validation depuis plus de 24 h.",
                Level.WARNING, RETURN_REMINDER, refs(trip));
    }

    private static Map<String, Object> refs(TripEntity trip) {
        return AppNotifier.refs("tripId", trip.getId());
    }

    private static String code(TripEntity trip) {
        return trip.getTripCode() != null ? trip.getTripCode() : "";
    }

    private static String reasonPart(String reason) {
        return reason == null || reason.isBlank() ? "" : " Motif : " + reason.trim() + ".";
    }

    private static String num(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
