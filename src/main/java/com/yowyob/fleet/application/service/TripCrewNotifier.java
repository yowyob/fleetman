package com.yowyob.fleet.application.service;

import com.yowyob.fleet.application.service.AppNotifier.Level;
import com.yowyob.fleet.domain.model.TripCrewMember;
import com.yowyob.fleet.domain.ports.out.TripCrewPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Notifications in-app des chauffeurs équipiers (jamais d'e-mail ni de SMS) : ajout, retrait,
 * annulation, suppression et modification d'horaire du trajet. Les personnes externes n'ont pas de
 * compte : elles ne sont pas notifiées. Un envoi n'échoue jamais l'action (AppNotifier).
 */
@Service
@RequiredArgsConstructor
public class TripCrewNotifier {

    public static final String CREW_ADDED = "TRIP_CREW_ADDED";
    public static final String CREW_REMOVED = "TRIP_CREW_REMOVED";

    private final AppNotifier notifier;
    private final TripCrewPersistencePort crew;

    public static String roleLabel(String role) {
        return "CO_DRIVER".equals(role) ? "second chauffeur" : "assistant";
    }

    public Mono<Void> added(TripEntity trip, TripCrewMember member, UUID actorId) {
        if (member.driverId() == null) return Mono.empty();
        return TripNotifier.silenced().flatMap(silent -> silent ? Mono.<Void>empty() : notifier.toUser(member.driverId(), actorId, "Ajouté à l'équipage d'un trajet",
                "Vous êtes " + roleLabel(member.role()) + " du trajet " + code(trip) + " le "
                        + TripNotifier.when(trip.getStartDate(), trip.getStartTime())
                        + returnPart(trip) + destinationPart(trip) + ".",
                Level.INFO, CREW_ADDED, refs(trip)));
    }

    public Mono<Void> removed(TripEntity trip, TripCrewMember member, UUID actorId, String reason) {
        if (member.driverId() == null) return Mono.empty();
        return notifier.toUser(member.driverId(), actorId, "Retiré de l'équipage",
                "Vous ne faites plus partie de l'équipage du trajet " + code(trip) + " du "
                        + TripNotifier.when(trip.getStartDate(), trip.getStartTime()) + "."
                        + (reason != null ? " Motif : " + reason + "." : ""),
                Level.WARNING, CREW_REMOVED, refs(trip));
    }

    public Mono<Void> cancelled(TripEntity trip, UUID actorId, String reason) {
        String why = reason != null && !reason.isBlank() ? " Motif : " + reason.trim() + "." : "";
        return toCrew(trip, actorId, "Trajet annulé", "Le trajet " + code(trip) + " du "
                + TripNotifier.when(trip.getStartDate(), trip.getStartTime()) + " dont vous êtes équipier est annulé." + why,
                Level.WARNING, TripNotifier.TRIP_CANCELLED, refs(trip));
    }

    public Mono<Void> deleted(TripEntity trip, UUID actorId) {
        return toCrew(trip, actorId, "Trajet supprimé", "Le trajet " + code(trip) + " du "
                + TripNotifier.when(trip.getStartDate(), trip.getStartTime()) + " dont vous étiez équipier est supprimé.",
                Level.WARNING, TripNotifier.TRIP_DELETED, Map.of());
    }

    public Mono<Void> updated(TripEntity trip, UUID actorId, List<String> changes) {
        if (changes == null || changes.isEmpty()) return Mono.empty();
        return toCrew(trip, actorId, "Trajet modifié", "Trajet " + code(trip) + " (vous êtes équipier) : "
                + String.join(", ", changes) + ".", Level.INFO, TripNotifier.TRIP_UPDATED, refs(trip));
    }

    private Mono<Void> toCrew(TripEntity trip, UUID actorId, String title, String message, Level level,
                              String event, Map<String, Object> refs) {
        return crew.findActiveByTrip(trip.getId())
                .filter(m -> m.driverId() != null)
                .map(TripCrewMember::driverId)
                .collectList()
                .flatMap(ids -> notifier.toUsers(ids, actorId, title, message, level, event, refs))
                .onErrorResume(e -> Mono.empty());
    }

    private static Map<String, Object> refs(TripEntity trip) {
        return AppNotifier.refs("tripId", trip.getId());
    }

    private static String code(TripEntity trip) {
        return trip.getTripCode() != null ? trip.getTripCode() : "";
    }

    private static String returnPart(TripEntity trip) {
        return trip.getScheduledReturnDatetime() == null ? ""
                : ", retour prévu le " + TripNotifier.when(trip.getScheduledReturnDatetime());
    }

    private static String destinationPart(TripEntity trip) {
        String d = trip.getDestinationLocation();
        return d == null || d.isBlank() ? "" : ", destination " + d.trim();
    }
}
