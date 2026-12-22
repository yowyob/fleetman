package com.yowyob.fleet.domain.exception;

import org.springframework.http.HttpStatus;

/** Attelage d'une remorque au trajet : codes CPL_1001… */
public class TripCouplingException extends DomainException {

    protected TripCouplingException(String message, HttpStatus status, String code) {
        super(message, status, code);
    }

    public static TripCouplingException trailerAsMainVehicle() {
        return new TripCouplingException("Une remorque ne roule pas seule : choisissez un camion ou un tracteur routier "
                + "comme véhicule du trajet, puis attelez-lui la remorque.", HttpStatus.UNPROCESSABLE_ENTITY, "CPL_1001");
    }

    public static TripCouplingException notEditable() {
        return new TripCouplingException("La remorque ne s'attelle ou ne se dételle que sur un trajet planifié, pas encore parti.",
                HttpStatus.CONFLICT, "CPL_1002");
    }

    public static TripCouplingException notATrailer() {
        return new TripCouplingException("Le véhicule choisi n'est pas une remorque.", HttpStatus.BAD_REQUEST, "CPL_1003");
    }

    public static TripCouplingException cannotTow(String vehicleTypeLabel) {
        return new TripCouplingException("Ce véhicule (" + vehicleTypeLabel + ") ne peut pas tracter de remorque : "
                + "seuls un camion, un tracteur routier ou un pickup (remorque légère) le peuvent.",
                HttpStatus.UNPROCESSABLE_ENTITY, "CPL_1004");
    }

    public static TripCouplingException otherFleet() {
        return new TripCouplingException("Cette remorque n'appartient pas à la flotte du trajet.",
                HttpStatus.UNPROCESSABLE_ENTITY, "CPL_1005");
    }

    public static TripCouplingException trailerUnavailable(String status) {
        return new TripCouplingException("Cette remorque n'est pas disponible (état : " + status + ").",
                HttpStatus.CONFLICT, "CPL_1006");
    }

    public static TripCouplingException trailerBusy(String tripCode) {
        return new TripCouplingException("Cette remorque est déjà engagée sur ce créneau (trajet " + tripCode + ").",
                HttpStatus.CONFLICT, "CPL_1007");
    }

    public static TripCouplingException coDriverNotQualified(String name, String reason) {
        return new TripCouplingException("Le second chauffeur " + name + " ne peut pas conduire avec la remorque : " + reason,
                HttpStatus.UNPROCESSABLE_ENTITY, "CPL_1008");
    }

    public static TripCouplingException newVehicleCannotTow() {
        return new TripCouplingException("Le nouveau véhicule ne peut pas tracter la remorque attelée : "
                + "dételez d'abord la remorque, ou choisissez un véhicule qui peut la tracter.",
                HttpStatus.CONFLICT, "CPL_1009");
    }

    public static TripCouplingException trailerNotFound() {
        return new TripCouplingException("Remorque introuvable.", HttpStatus.NOT_FOUND, "CPL_1010");
    }

    public static TripCouplingException lightTrailerOnly() {
        return new TripCouplingException("Un pickup ne tracte qu'une remorque légère : pour cette remorque, "
                + "choisissez un camion ou un tracteur routier.", HttpStatus.UNPROCESSABLE_ENTITY, "CPL_1012");
    }

    public static TripCouplingException trailerOccupied() {
        return new TripCouplingException("Cette remorque est déjà en route sur un autre trajet.", HttpStatus.CONFLICT, "CPL_1011");
    }
}
