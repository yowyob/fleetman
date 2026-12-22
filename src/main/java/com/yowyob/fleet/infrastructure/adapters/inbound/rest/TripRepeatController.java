package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.TripRepeatService;
import com.yowyob.fleet.domain.exception.TripRepeatException;
import com.yowyob.fleet.domain.model.TripRecurrence;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.infrastructure.config.OpenApiConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Trajets répétés : trame d'un trajet (dupliquer), répétition sur plusieurs dates, séries et
 * modèles de trajet par flotte. Gestionnaires de la flotte ; l'admin de l'organisation lit.
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@SecurityRequirement(name = "bearerAuth")
@Tag(name = OpenApiConfig.TAG_TRIPS_MGT)
@PreAuthorize("hasAnyRole('FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')")
public class TripRepeatController {

    private final TripRepeatService service;

    private UUID userId(Authentication auth) {
        return ((AuthPort.UserDetail) auth.getPrincipal()).id();
    }

    public record RepeatRequest(List<LocalDate> dates, String rule, List<String> daysOfWeek, LocalDate from,
                                LocalDate until, LocalTime startTime, Boolean keepResources) {}

    public record CancelSeriesRequest(String reason) {}

    public record CreateTemplateRequest(UUID sourceTripId, String name) {}

    public record RenameTemplateRequest(String name) {}

    // ── Dupliquer, répéter, séries ───────────────────────────────────────────

    @GetMapping("/trips/{id}/template")
    @Operation(summary = "Trame d'un trajet (pour le dupliquer) ; avec une date, re-vérifie le véhicule et le chauffeur proposés")
    public Mono<TripRepeatService.TripTemplateView> tripTemplate(
            @PathVariable UUID id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.TIME) LocalTime startTime,
            Authentication auth) {
        return service.tripTemplate(id, userId(auth), startDate, startTime);
    }

    @PostMapping("/trips/{id}/repeat")
    @Operation(summary = "Répéter un trajet sur plusieurs dates (liste ou règle) : rapport par date, jamais tout ou rien")
    public Mono<TripRepeatService.RepeatReport> repeat(@PathVariable UUID id, @RequestBody RepeatRequest req,
                                                       Authentication auth) {
        return Mono.defer(() -> service.repeat(id, userId(auth), toCommand(req)));
    }

    @GetMapping("/trips/{id}/series")
    @Operation(summary = "Série du trajet (trajets créés ensemble par une répétition)")
    public Mono<TripRepeatService.SeriesView> series(@PathVariable UUID id, Authentication auth) {
        return service.seriesOfTrip(id, userId(auth));
    }

    @PostMapping("/trips/series/{seriesId}/cancel-upcoming")
    @Operation(summary = "Annuler les trajets à venir de la série (encore planifiés), motif obligatoire")
    public Mono<TripRepeatService.CancelReport> cancelUpcoming(@PathVariable UUID seriesId,
                                                               @RequestBody(required = false) CancelSeriesRequest req,
                                                               Authentication auth) {
        return service.cancelUpcoming(seriesId, userId(auth), req != null ? req.reason() : null);
    }

    // ── Modèles ──────────────────────────────────────────────────────────────

    @GetMapping("/trip-templates")
    @Operation(summary = "Modèles de trajet des flottes visibles (ou d'une flotte)")
    public Flux<TripRepeatService.TemplateView> listTemplates(@RequestParam(required = false) UUID fleetId,
                                                              Authentication auth) {
        return service.listTemplates(userId(auth), fleetId);
    }

    @GetMapping("/trip-templates/{id}")
    @Operation(summary = "Un modèle de trajet ; avec une date, re-vérifie le véhicule et le chauffeur proposés")
    public Mono<TripRepeatService.TemplateView> getTemplate(
            @PathVariable UUID id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.TIME) LocalTime startTime,
            Authentication auth) {
        return service.getTemplate(id, userId(auth), startDate, startTime);
    }

    @PostMapping("/trip-templates")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Enregistrer un trajet comme modèle nommé (gestionnaire de la flotte)")
    public Mono<TripRepeatService.TemplateView> createTemplate(@RequestBody CreateTemplateRequest req,
                                                               Authentication auth) {
        if (req == null || req.sourceTripId() == null) {
            return Mono.error(TripRepeatException.invalidRequest("Le trajet d'origine est obligatoire."));
        }
        return service.createFromTrip(userId(auth), req.sourceTripId(), req.name());
    }

    @PatchMapping("/trip-templates/{id}")
    @Operation(summary = "Renommer un modèle de trajet")
    public Mono<TripRepeatService.TemplateView> renameTemplate(@PathVariable UUID id,
                                                               @RequestBody RenameTemplateRequest req,
                                                               Authentication auth) {
        return service.rename(id, userId(auth), req != null ? req.name() : null);
    }

    @DeleteMapping("/trip-templates/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Supprimer un modèle de trajet (retiré des listes)")
    public Mono<Void> deleteTemplate(@PathVariable UUID id, Authentication auth) {
        return service.delete(id, userId(auth));
    }

    static TripRepeatService.RepeatCommand toCommand(RepeatRequest req) {
        if (req == null) throw TripRepeatException.invalidRequest("Requête de répétition vide.");
        TripRecurrence.Rule rule = null;
        if (req.rule() != null && !req.rule().isBlank()) {
            try {
                rule = TripRecurrence.Rule.valueOf(req.rule().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw TripRepeatException.invalidRequest("Règle inconnue (chaque jour, jours ouvrés ou jours choisis).");
            }
        }
        Set<DayOfWeek> days = null;
        if (req.daysOfWeek() != null && !req.daysOfWeek().isEmpty()) {
            days = EnumSet.noneOf(DayOfWeek.class);
            for (String d : req.daysOfWeek()) {
                try {
                    days.add(DayOfWeek.valueOf(d.trim().toUpperCase(Locale.ROOT)));
                } catch (RuntimeException e) {
                    throw TripRepeatException.invalidRequest("Jour de la semaine inconnu : " + d + ".");
                }
            }
        }
        return new TripRepeatService.RepeatCommand(req.dates(), rule, days, req.from(), req.until(), req.startTime(),
                req.keepResources());
    }
}
