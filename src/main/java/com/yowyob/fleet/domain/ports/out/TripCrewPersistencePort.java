package com.yowyob.fleet.domain.ports.out;

import com.yowyob.fleet.domain.model.TripCrewMember;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.UUID;

/** Équipage des trajets ({@code fleet.trip_crew}). */
public interface TripCrewPersistencePort {

    /** Équipiers actuels (non retirés) du trajet, dans l'ordre d'ajout. */
    Flux<TripCrewMember> findActiveByTrip(UUID tripId);

    /** Tous les équipiers du trajet, retirés compris (historique). */
    Flux<TripCrewMember> findAllByTrip(UUID tripId);

    /** Équipiers actuels de plusieurs trajets (listes). */
    Flux<TripCrewMember> findActiveByTrips(Collection<UUID> tripIds);

    /** Places où ce chauffeur est équipier actuel (tous trajets). */
    Flux<TripCrewMember> findActiveByDriver(UUID driverId);

    Mono<TripCrewMember> insert(TripCrewMember member);

    /** Marque l'équipier retiré ; faux s'il ne l'était déjà plus ou n'appartient pas au trajet. */
    Mono<Boolean> markRemoved(UUID tripId, UUID memberId, UUID removedBy, String reason, LocalDateTime at);

    /** Places assises du véhicule ({@code vehicles.total_seat_number}), vide si inconnues. */
    Mono<Integer> seatCount(UUID vehicleId);

    /** Passagers prévus au manifeste du trajet (lignes PASSENGER). */
    Mono<Integer> passengerCount(UUID tripId);

    /** Nom complet et téléphone d'un utilisateur local ; vide s'il n'existe pas. */
    Mono<Identity> identity(UUID userId);

    /** Ce chauffeur est-il équipier actuel du trajet (second chauffeur seulement si {@code coDriverOnly}) ? */
    Mono<Boolean> isActiveMember(UUID tripId, UUID driverId, boolean coDriverOnly);

    record Identity(String fullName, String phone) {}
}
