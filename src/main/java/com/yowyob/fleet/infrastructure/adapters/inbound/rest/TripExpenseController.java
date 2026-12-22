package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.TripExpenseService;
import com.yowyob.fleet.domain.model.Expense;
import com.yowyob.fleet.domain.model.TripExpenseRules;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.ExpenseResponse;
import com.yowyob.fleet.infrastructure.config.OpenApiConfig;
import com.yowyob.fleet.infrastructure.config.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Frais rattachés au trajet : liste, totaux et déclaration (chauffeur du trajet ou gestionnaire). */
@RestController
@RequestMapping("/api/v1/trips")
@RequiredArgsConstructor
@Tag(name = OpenApiConfig.TAG_TRIPS_OPS)
@SecurityRequirement(name = "bearerAuth")
public class TripExpenseController {

    private static final String CREW = "hasAnyRole('FLEET_DRIVER', 'FLEET_MANAGER', 'FLEET_ADMIN', 'FLEET_SUPER_ADMIN')";

    private final TripExpenseService tripExpenses;

    public record TripExpenseRequest(
            @NotNull(message = "Le type de dépense est obligatoire.") Expense.ExpenseType expenseType,
            @NotNull(message = "Le montant est obligatoire.")
            @Positive(message = "Le montant doit être strictement positif.") BigDecimal amount,
            String description,
            LocalDateTime expenseDate,
            UUID vehicleId,
            UUID driverId,
            String receiptUrl,
            String receiptName,
            String receiptMime) {
    }

    public record Amounts(BigDecimal approved, BigDecimal pending, BigDecimal rejected, BigDecimal committed, int count) {
        static Amounts of(TripExpenseRules.Bucket b) {
            return new Amounts(b.approved(), b.pending(), b.rejected(), b.committed(), b.count());
        }
    }

    public record TripExpensesResponse(UUID tripId, String tripCode, String tripStatus, UUID vehicleId,
                                       String vehiclePlate, UUID driverId, LocalDateTime departedAt,
                                       LocalDateTime endedAt, boolean canDeclare, LocalDateTime declarableUntil,
                                       List<ExpenseResponse> expenses, Amounts totals, Map<String, Amounts> byType,
                                       BigDecimal fuelConsumedLiters, BigDecimal refueledLiters) {
    }

    @GetMapping("/{id}/expenses")
    @PreAuthorize(CREW)
    @Operation(summary = "Frais du trajet",
            description = "Frais rattachés au trajet (péages, stationnement, repas, hébergement, amendes, pleins, incidents) "
                    + "avec les totaux par type et par statut (approuvé, en attente ; rejetés à part) et le carburant "
                    + "consommé (L). Chauffeur du trajet ou gestionnaire de sa flotte.")
    public Mono<TripExpensesResponse> list(@PathVariable UUID id, Authentication auth) {
        return tripExpenses.view(id, AuthPrincipal.userId(auth)).map(v -> {
            Map<String, Amounts> byType = new LinkedHashMap<>();
            v.totals().byType().forEach((k, b) -> byType.put(k, Amounts.of(b)));
            TripExpenseService.TripRef t = v.trip();
            return new TripExpensesResponse(t.id(), t.code(), t.status(), t.vehicleId(), t.vehiclePlate(), t.driverId(),
                    t.departedAt(), t.endedAt(), v.canDeclare(), v.declarableUntil(),
                    v.expenses().stream().map(ExpenseResponse::from).toList(),
                    Amounts.of(v.totals().overall()), byType, v.fuelConsumedLiters(), v.refueledLiters());
        });
    }

    @PostMapping("/{id}/expenses")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize(CREW)
    @Operation(summary = "Déclarer un frais sur le trajet",
            description = "Frais manuel (TOLL, PARKING, MEAL, LODGING, FINE, OTHER) rattaché au trajet, sur son véhicule : "
                    + "trajet parti, arrivé, retour déclaré ou terminé depuis moins de 48 h ; date entre le départ réel "
                    + "et la fin réelle + 48 h. En attente de validation, reçu exigé pour l'approuver.")
    public Mono<ExpenseResponse> declare(@PathVariable UUID id, @Valid @RequestBody TripExpenseRequest request,
                                         Authentication auth) {
        return tripExpenses.declare(id, AuthPrincipal.userId(auth), new TripExpenseService.DeclareCommand(
                        request.expenseType(), request.amount(), request.description(), request.expenseDate(),
                        request.vehicleId(), request.driverId(), request.receiptUrl(), request.receiptName(),
                        request.receiptMime()))
                .map(ExpenseResponse::from);
    }
}
