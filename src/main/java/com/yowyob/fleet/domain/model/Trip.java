package com.yowyob.fleet.domain.model;

import java.math.BigDecimal;
import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Entité de domaine : Trajet (aller-retour complet).
 * Piloté exclusivement par le Fleet Manager.
 * Cycle de vie : SCHEDULED → DEPARTED → ARRIVED → (RETURN_DECLARED) → COMPLETED | CANCELLED | MISSED
 */
public class Trip {

    /** Planifié → parti → arrivé à destination (livraison) → retour (terminé) ; ou annulé / manqué. */
    public enum Status {
        SCHEDULED,
        DEPARTED,
        ARRIVED,
        /** Retour déclaré par le chauffeur, à valider par le gestionnaire (ressources libérées). */
        RETURN_DECLARED,
        COMPLETED,
        CANCELLED,
        MISSED,
    }

    // ── Identité ──────────────────────────────────────────────────────────────
    private UUID id;
    private String tripCode; // TRJ-2026-0001
    private UUID vehicleId;
    private UUID driverId;
    private UUID fleetId;
    private UUID createdBy; // ID du manager qui a créé
    private Status status;

    // ── Départ ────────────────────────────────────────────────────────────────
    private LocalDate startDate;
    private LocalTime startTime;
    private String departureLocation;
    private BigDecimal departureLat;
    private BigDecimal departureLng;
    private BigDecimal departureKmIndex;
    private BigDecimal departureFuelIndex;

    // ── Retour ────────────────────────────────────────────────────────────────
    private LocalDate endDate;
    private LocalTime endTime;
    private String returnLocation;
    private BigDecimal returnLat;
    private BigDecimal returnLng;
    private BigDecimal returnKmIndex;
    private BigDecimal returnFuelIndex;
    private Instant returnRegisteredAt;
    private LocalDateTime scheduledReturnDatetime;

    // ── Mission ───────────────────────────────────────────────────────────────
    private String missionObject;
    // Destination et arrivée (livraison)
    private String destinationLocation;
    private BigDecimal destinationLat;
    private BigDecimal destinationLng;
    private LocalDateTime arrivedAt;
    private String arrivalLocation;
    private String arrivalNotes;
    /** Poste (affectation) pendant lequel le trajet est effectué. */
    private UUID assignmentId;
    private Instant departureRegisteredAt;

    // ── Valeurs calculées ─────────────────────────────────────────────────────
    private Double distanceKm; // ancien champ (GPS)
    private Integer durationMinutes;
    private BigDecimal computedDistanceKm; // calculé : returnKm - departureKm
    private BigDecimal computedFuelConsumed; // calculé : departureFuel - returnFuel

    // ── Annulation ────────────────────────────────────────────────────────────
    private String cancelReason;
    private Instant cancelledAt;

    // ── Interruption ──────────────────────────────────────────────────────────
    private LocalDateTime interruptedAt;
    private LocalDateTime resumedAt;
    private UUID interruptionIncidentId;

    // ── Détails de mission ────────────────────────────────────────────────────
    private List<TripDetail> details;

    // ── Constructeur complet ──────────────────────────────────────────────────
    public Trip(
        UUID id,
        String tripCode,
        UUID vehicleId,
        UUID driverId,
        UUID fleetId,
        UUID createdBy,
        Status status,
        LocalDate startDate,
        LocalTime startTime,
        String departureLocation,
        BigDecimal departureLat,
        BigDecimal departureLng,
        BigDecimal departureKmIndex,
        BigDecimal departureFuelIndex,
        LocalDate endDate,
        LocalTime endTime,
        String returnLocation,
        BigDecimal returnLat,
        BigDecimal returnLng,
        BigDecimal returnKmIndex,
        BigDecimal returnFuelIndex,
        Instant returnRegisteredAt,
        LocalDateTime scheduledReturnDatetime,
        String missionObject,
        Instant departureRegisteredAt,
        Double distanceKm,
        Integer durationMinutes,
        BigDecimal computedDistanceKm,
        BigDecimal computedFuelConsumed,
        String cancelReason,
        Instant cancelledAt,
        List<TripDetail> details
    ) {
        this.id = id;
        this.tripCode = tripCode;
        this.vehicleId = vehicleId;
        this.driverId = driverId;
        this.fleetId = fleetId;
        this.createdBy = createdBy;
        this.status = status;
        this.startDate = startDate;
        this.startTime = startTime;
        this.departureLocation = departureLocation;
        this.departureLat = departureLat;
        this.departureLng = departureLng;
        this.departureKmIndex = departureKmIndex;
        this.departureFuelIndex = departureFuelIndex;
        this.endDate = endDate;
        this.endTime = endTime;
        this.returnLocation = returnLocation;
        this.returnLat = returnLat;
        this.returnLng = returnLng;
        this.returnKmIndex = returnKmIndex;
        this.returnFuelIndex = returnFuelIndex;
        this.returnRegisteredAt = returnRegisteredAt;
        this.scheduledReturnDatetime = scheduledReturnDatetime;
        this.missionObject = missionObject;
        this.departureRegisteredAt = departureRegisteredAt;
        this.distanceKm = distanceKm;
        this.durationMinutes = durationMinutes;
        this.computedDistanceKm = computedDistanceKm;
        this.computedFuelConsumed = computedFuelConsumed;
        this.cancelReason = cancelReason;
        this.cancelledAt = cancelledAt;
        this.details = details != null ? details : new ArrayList<>();
    }

    // ── Getters ───────────────────────────────────────────────────────────────
    public UUID getId() {
        return id;
    }

    public String getTripCode() {
        return tripCode;
    }

    public UUID getVehicleId() {
        return vehicleId;
    }

    public UUID getDriverId() {
        return driverId;
    }

    public UUID getFleetId() {
        return fleetId;
    }

    public UUID getCreatedBy() {
        return createdBy;
    }

    public Status getStatus() {
        return status;
    }

    public LocalDate getStartDate() {
        return startDate;
    }

    public LocalTime getStartTime() {
        return startTime;
    }

    public String getDepartureLocation() {
        return departureLocation;
    }

    public BigDecimal getDepartureLat() {
        return departureLat;
    }

    public BigDecimal getDepartureLng() {
        return departureLng;
    }

    public BigDecimal getDepartureKmIndex() {
        return departureKmIndex;
    }

    public BigDecimal getDepartureFuelIndex() {
        return departureFuelIndex;
    }

    public LocalDate getEndDate() {
        return endDate;
    }

    public LocalTime getEndTime() {
        return endTime;
    }

    public String getReturnLocation() {
        return returnLocation;
    }

    public BigDecimal getReturnLat() {
        return returnLat;
    }

    public BigDecimal getReturnLng() {
        return returnLng;
    }

    public BigDecimal getReturnKmIndex() {
        return returnKmIndex;
    }

    public BigDecimal getReturnFuelIndex() {
        return returnFuelIndex;
    }

    public Instant getReturnRegisteredAt() {
        return returnRegisteredAt;
    }

    public LocalDateTime getScheduledReturnDatetime() {
        return scheduledReturnDatetime;
    }

    public String getMissionObject() {
        return missionObject;
    }



    public Instant getDepartureRegisteredAt() {
        return departureRegisteredAt;
    }


    public Double getDistanceKm() {
        return distanceKm;
    }

    public Integer getDurationMinutes() {
        return durationMinutes;
    }

    public BigDecimal getComputedDistanceKm() {
        return computedDistanceKm;
    }

    public BigDecimal getComputedFuelConsumed() {
        return computedFuelConsumed;
    }

    public String getCancelReason() {
        return cancelReason;
    }

    public Instant getCancelledAt() {
        return cancelledAt;
    }

    public List<TripDetail> getDetails() {
        return details;
    }

    // ── Setters (mutations métier) ────────────────────────────────────────────
    public void setId(UUID id) {
        this.id = id;
    }

    public void setTripCode(String tripCode) {
        this.tripCode = tripCode;
    }

    public void setDriverId(UUID driverId) {
        this.driverId = driverId;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public void setEndDate(LocalDate endDate) {
        this.endDate = endDate;
    }

    public void setEndTime(LocalTime endTime) {
        this.endTime = endTime;
    }

    public void setReturnLocation(String returnLocation) {
        this.returnLocation = returnLocation;
    }

    public void setReturnKmIndex(BigDecimal returnKmIndex) {
        this.returnKmIndex = returnKmIndex;
    }

    public void setReturnFuelIndex(BigDecimal returnFuelIndex) {
        this.returnFuelIndex = returnFuelIndex;
    }

    public void setReturnRegisteredAt(Instant returnRegisteredAt) {
        this.returnRegisteredAt = returnRegisteredAt;
    }

    public void setComputedDistanceKm(BigDecimal computedDistanceKm) {
        this.computedDistanceKm = computedDistanceKm;
    }

    public void setComputedFuelConsumed(BigDecimal computedFuelConsumed) {
        this.computedFuelConsumed = computedFuelConsumed;
    }

    public void setDistanceKm(Double distanceKm) {
        this.distanceKm = distanceKm;
    }

    public void setDurationMinutes(Integer durationMinutes) {
        this.durationMinutes = durationMinutes;
    }



    public void setVehicleId(UUID vehicleId) {
        this.vehicleId = vehicleId;
    }

    public void setDepartureLocation(String departureLocation) {
        this.departureLocation = departureLocation;
    }

    public void setDepartureKmIndex(BigDecimal departureKmIndex) {
        this.departureKmIndex = departureKmIndex;
    }

    public void setDepartureFuelIndex(BigDecimal departureFuelIndex) {
        this.departureFuelIndex = departureFuelIndex;
    }

    public void setMissionObject(String missionObject) {
        this.missionObject = missionObject;
    }

    public void setStartDate(LocalDate startDate) {
        this.startDate = startDate;
    }

    public void setStartTime(LocalTime startTime) {
        this.startTime = startTime;
    }

    public void setCancelReason(String cancelReason) {
        this.cancelReason = cancelReason;
    }

    public void setCancelledAt(Instant cancelledAt) {
        this.cancelledAt = cancelledAt;
    }

    // ── Interruption (véhicule immobilisé par un incident grave en cours de trajet) ──

    public LocalDateTime getInterruptedAt() {
        return interruptedAt;
    }

    public LocalDateTime getResumedAt() {
        return resumedAt;
    }

    public UUID getInterruptionIncidentId() {
        return interruptionIncidentId;
    }

    /** Trajet en cours interrompu et pas encore repris (véhicule de remplacement ou libéré). */
    public boolean isInterrupted() {
        return interruptedAt != null && resumedAt == null;
    }

    public void setInterruption(LocalDateTime interruptedAt, LocalDateTime resumedAt, UUID incidentId) {
        this.interruptedAt = interruptedAt;
        this.resumedAt = resumedAt;
        this.interruptionIncidentId = incidentId;
    }

    public void setDetails(List<TripDetail> details) {
        this.details = details;
    }

    // ── Destination, arrivée, poste ──────────────────────────────────────────

    public String getDestinationLocation() { return destinationLocation; }
    public BigDecimal getDestinationLat() { return destinationLat; }
    public BigDecimal getDestinationLng() { return destinationLng; }
    public LocalDateTime getArrivedAt() { return arrivedAt; }
    public String getArrivalLocation() { return arrivalLocation; }
    public String getArrivalNotes() { return arrivalNotes; }
    public UUID getAssignmentId() { return assignmentId; }

    public void setDestination(String location, BigDecimal lat, BigDecimal lng) {
        this.destinationLocation = location;
        this.destinationLat = lat;
        this.destinationLng = lng;
    }

    public void setArrival(LocalDateTime at, String location, String notes) {
        this.arrivedAt = at;
        this.arrivalLocation = location;
        this.arrivalNotes = notes;
    }

    public void setAssignmentId(UUID assignmentId) { this.assignmentId = assignmentId; }

    /** Arrêts de la tournée, dans l'ordre de passage prévu. */
    private List<TripStop> stops = new ArrayList<>();
    public List<TripStop> getStops() { return stops; }
    public void setStops(List<TripStop> stops) { this.stops = stops != null ? stops : new ArrayList<>(); }

    /**
     * Plate of the trip's vehicle, filled for the driver's own trip views: a driver may no longer
     * read a vehicle he drove in the past, but his trip history must still show which one it was.
     */
    private String vehiclePlate;
    public String getVehiclePlate() { return vehiclePlate; }
    public void setVehiclePlate(String vehiclePlate) { this.vehiclePlate = vehiclePlate; }

    /** Remorque attelée au véhicule du trajet (nulle sans remorque) et sa plaque. */
    private UUID trailerId;
    private String trailerPlate;
    public UUID getTrailerId() { return trailerId; }
    public void setTrailerId(UUID trailerId) { this.trailerId = trailerId; }
    public String getTrailerPlate() { return trailerPlate; }
    public void setTrailerPlate(String trailerPlate) { this.trailerPlate = trailerPlate; }
}
