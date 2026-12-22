package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.ResourceAvailabilityService;
import com.yowyob.fleet.application.service.TripCrewService;
import com.yowyob.fleet.domain.model.TripCrewMember;
import com.yowyob.fleet.infrastructure.config.OpenApiConfig;
import com.yowyob.fleet.infrastructure.config.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

/** Équipage du trajet : second chauffeur et assistants (codes CRW_9xx). */
@RestController
@RequestMapping("/api/v1/trips")
@RequiredArgsConstructor
@Tag(name = OpenApiConfig.TAG_TRIPS_OPS)
@SecurityRequirement(name = "bearerAuth")
public class TripCrewController {

    private static final String MANAGERS = "hasAnyRole('FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')";
    private static final String CREW = "hasAnyRole('FLEET_DRIVER', 'FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')";

    private final TripCrewService crew;

    public record AddCrewRequest(
            @NotBlank(message = "Le rôle de l'équipier est obligatoire.") String role,
            UUID driverId,
            @Size(max = 150) String fullName,
            @Size(max = 30) String phone) {}

    public record RemoveCrewRequest(@Size(max = 500) String reason) {}

    @GetMapping("/{tripId}/crew")
    @PreAuthorize(CREW)
    @Operation(summary = "Équipage du trajet (history=true : retraits compris)")
    public Flux<TripCrewMember> list(@PathVariable UUID tripId,
                                     @RequestParam(defaultValue = "false") boolean history,
                                     Authentication auth) {
        return crew.list(tripId, AuthPrincipal.userId(auth), history);
    }

    @PostMapping("/{tripId}/crew")
    @PreAuthorize(MANAGERS)
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Ajouter un équipier : second chauffeur (CO_DRIVER) ou assistant (chauffeur de la flotte ou personne externe)")
    public Mono<TripCrewMember> add(@PathVariable UUID tripId, @Valid @RequestBody AddCrewRequest body, Authentication auth) {
        return crew.add(tripId, AuthPrincipal.userId(auth),
                new TripCrewService.AddCommand(body.role(), body.driverId(), body.fullName(), body.phone()));
    }

    @PostMapping("/{tripId}/crew/{memberId}/remove")
    @PreAuthorize(MANAGERS)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Retirer un équipier (motif obligatoire pendant le trajet)")
    public Mono<Void> remove(@PathVariable UUID tripId, @PathVariable UUID memberId,
                             @Valid @RequestBody(required = false) RemoveCrewRequest body, Authentication auth) {
        return crew.remove(tripId, memberId, AuthPrincipal.userId(auth), body != null ? body.reason() : null);
    }

    @GetMapping("/{tripId}/crew/candidates")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Chauffeurs de la flotte libres sur le créneau du trajet, pour l'équipage")
    public Flux<TripCrewService.Candidate> candidatesForTrip(@PathVariable UUID tripId, Authentication auth) {
        return crew.candidates(AuthPrincipal.userId(auth),
                new TripCrewService.CandidateQuery(tripId, null, null, null, null, null));
    }

    @GetMapping("/crew/candidates")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Chauffeurs libres sur un créneau à planifier (formulaire de planification)")
    public Flux<TripCrewService.Candidate> candidatesForSlot(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.TIME) LocalTime startTime,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime scheduledReturn,
            @RequestParam(required = false) UUID fleetId,
            @RequestParam(required = false) UUID vehicleId,
            @RequestParam(required = false) UUID driverId,
            Authentication auth) {
        LocalDateTime start = ResourceAvailabilityService.slotStart(startDate, startTime);
        return crew.candidates(AuthPrincipal.userId(auth), new TripCrewService.CandidateQuery(null, fleetId, vehicleId, driverId,
                start, ResourceAvailabilityService.slotEnd(scheduledReturn)));
    }

    @GetMapping("/crew/summary")
    @PreAuthorize(MANAGERS)
    @Operation(summary = "Équipages actuels de plusieurs trajets (indicateur de la liste)")
    public Flux<TripCrewService.TripCrewSummary> summary(@RequestParam List<UUID> tripIds, Authentication auth) {
        return crew.summary(AuthPrincipal.userId(auth), tripIds);
    }

    @GetMapping("/my-crew")
    @PreAuthorize("hasRole('FLEET_DRIVER')")
    @Operation(summary = "Trajets du chauffeur connecté en tant qu'équipier, avec son rôle")
    public Flux<TripCrewService.CrewTrip> myCrewTrips(Authentication auth) {
        return crew.myCrewTrips(AuthPrincipal.userId(auth));
    }
}
