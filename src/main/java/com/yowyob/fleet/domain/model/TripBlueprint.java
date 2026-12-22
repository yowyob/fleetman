package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.ports.in.ManageTripUseCase.CreateTripCommand;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase.TripDetailInput;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Trame d'un trajet : tout ce qu'il faut pour en planifier un semblable à une autre date, sans
 * rien de son exécution (jamais de relevés km / carburant, d'arrivée, de livraison ni de preuve).
 * La durée du créneau et l'écart de l'heure prévue de chaque arrêt par rapport au départ sont
 * conservés. {@code extensions} accueille les compléments d'autres modules (ex. équipage) sans
 * changer le format : un objet JSON libre recopié tel quel.
 */
public record TripBlueprint(
        int version,
        String departureLocation,
        BigDecimal departureLat,
        BigDecimal departureLng,
        String missionObject,
        /** Heure de départ d'origine, proposée par défaut. */
        LocalTime startTime,
        /** Durée du créneau (départ prévu → retour prévu), en minutes. */
        long durationMinutes,
        UUID vehicleId,
        UUID driverId,
        List<Stop> stops,
        List<Line> details,
        Map<String, Object> extensions
) {

    public static final int CURRENT_VERSION = 1;
    /** Durée retenue pour un ancien trajet sans retour prévu. */
    public static final long DEFAULT_DURATION_MINUTES = 240;

    /** Arrêt de la trame : contacts et consignes, heure prévue exprimée en écart au départ. */
    public record Stop(
            String stopType,
            String location,
            BigDecimal latitude,
            BigDecimal longitude,
            String contactName,
            String contactPhone,
            String instructions,
            /** Minutes après le départ prévu ; null = pas d'heure prévue. */
            Long offsetMinutes
    ) {}

    /** Ligne du manifeste : quantité prévue, rattachée à un arrêt par son indice. */
    public record Line(String itemType, String description, int quantity, BigDecimal weight, Integer stopIndex) {}

    public TripBlueprint {
        stops = stops != null ? List.copyOf(stops) : List.of();
        details = details != null ? List.copyOf(details) : List.of();
        extensions = extensions != null ? new LinkedHashMap<>(extensions) : new LinkedHashMap<>();
    }

    /** Trame d'un trajet existant, quel que soit son statut. */
    public static TripBlueprint fromTrip(Trip trip) {
        LocalDateTime start = LocalDateTime.of(trip.getStartDate(),
                trip.getStartTime() != null ? trip.getStartTime() : LocalTime.MIDNIGHT);
        long duration = trip.getScheduledReturnDatetime() != null
                ? Math.max(1, Duration.between(start, trip.getScheduledReturnDatetime()).toMinutes())
                : DEFAULT_DURATION_MINUTES;

        List<Stop> stops = new ArrayList<>();
        Map<UUID, Integer> indexOfStop = new HashMap<>();
        List<TripStop> source = trip.getStops() != null ? trip.getStops() : List.of();
        for (TripStop s : source) {
            indexOfStop.put(s.id(), stops.size());
            Long offset = s.plannedArrival() != null
                    ? Math.max(0, Duration.between(start, s.plannedArrival()).toMinutes())
                    : null;
            if (offset != null && offset > duration) offset = duration;
            stops.add(new Stop(s.stopType(), s.location(), s.latitude(), s.longitude(),
                    s.contactName(), s.contactPhone(), s.instructions(), offset));
        }
        if (stops.isEmpty() && trip.getDestinationLocation() != null && !trip.getDestinationLocation().isBlank()) {
            stops.add(new Stop("DELIVERY", trip.getDestinationLocation(), trip.getDestinationLat(),
                    trip.getDestinationLng(), null, null, null, null));
        }

        List<Line> lines = new ArrayList<>();
        List<TripDetail> details = trip.getDetails() != null ? trip.getDetails() : List.of();
        for (TripDetail d : details) {
            Integer index = d.getStopId() != null ? indexOfStop.get(d.getStopId()) : null;
            if (index == null && !stops.isEmpty()) index = stops.size() - 1;
            lines.add(new Line(d.getItemType() != null ? d.getItemType().name() : "OTHER", d.getDescription(),
                    d.getQuantity(), d.getWeight(), index));
        }

        return new TripBlueprint(CURRENT_VERSION, trip.getDepartureLocation(), trip.getDepartureLat(),
                trip.getDepartureLng(), trip.getMissionObject(), trip.getStartTime(), duration,
                trip.getVehicleId(), trip.getDriverId(), stops, lines, Map.of());
    }

    public LocalDateTime slotStart(LocalDate date, LocalTime time) {
        LocalTime t = time != null ? time : (startTime != null ? startTime : LocalTime.of(8, 0));
        return LocalDateTime.of(date, t);
    }

    public LocalDateTime slotEnd(LocalDateTime slotStart) {
        return slotStart.plusMinutes(durationMinutes > 0 ? durationMinutes : DEFAULT_DURATION_MINUTES);
    }

    /**
     * Commande de création d'un trajet semblable, au créneau donné, avec les ressources données.
     * Aucun relevé : ils seront saisis au départ réel.
     */
    public CreateTripCommand toCommand(LocalDate date, LocalTime time, UUID managerId, UUID fleetId,
                                       UUID vehicle, UUID driver) {
        LocalDateTime start = slotStart(date, time);
        LocalDateTime end = slotEnd(start);
        List<TripStopRules.StopInput> stopInputs = stops.stream()
                .map(s -> new TripStopRules.StopInput(s.stopType(), s.location(), s.latitude(), s.longitude(),
                        s.contactName(), s.contactPhone(), s.instructions(),
                        s.offsetMinutes() != null ? start.plusMinutes(s.offsetMinutes()) : null))
                .toList();
        List<TripDetailInput> lines = details.stream()
                .map(l -> new TripDetailInput(l.itemType(), l.description(), l.quantity(), l.weight(),
                        l.quantity(), l.stopIndex()))
                .toList();
        Stop last = stops.isEmpty() ? null : stops.get(stops.size() - 1);
        return new CreateTripCommand(vehicle, driver, fleetId, managerId, start.toLocalDate(), start.toLocalTime(),
                departureLocation, departureLat, departureLng, null, null, missionObject,
                last != null ? last.location() : null, last != null ? last.latitude() : null,
                last != null ? last.longitude() : null, end, lines, stopInputs);
    }
}
