package com.yowyob.fleet.application.service.integration;

import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.ports.out.IntegrationEventPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.NoTransactionException;
import org.springframework.transaction.reactive.TransactionSynchronization;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.util.concurrent.Queues;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Point d'entrée des services métier pour les événements des applications clientes
 * (missions, arrêts, véhicules ; contrat fleetman-events.v1).
 *
 * <p>Les services signalent un changement d'état déjà appliqué ; il est publié <b>après la validation</b>
 * de la transaction en cours (rien n'est publié si elle est annulée). Sans transaction (tâche planifiée,
 * consommateur Kafka), il est publié aussitôt. La publication se fait en tâche de fond et au mieux :
 * l'action métier n'attend pas Kafka et n'échoue jamais à cause de lui.
 *
 * <p>Ordre garanti : les lots (un par transaction validée, ou par appel hors transaction) passent par une
 * file unique et sont publiés l'un après l'autre, dans l'ordre de validation ; les événements d'un même
 * objet (mission, véhicule) arrivent donc sur Kafka dans l'ordre où les changements ont eu lieu.
 *
 * <p>Les changements d'une même transaction sont publiés ensemble et dans l'ordre : leur contexte
 * (mission, flotte, entreprise, demande d'affectation, références externes, véhicule) est lu en un
 * petit nombre de requêtes groupées, quel que soit le nombre de changements.
 *
 * <p>Seuls les statuts du contrat sont publiés ; un « changement » sans changement réel est ignoré.
 */
@Service
@Slf4j
public class IntegrationEventRecorder {

    static final Set<String> MISSION_STATUSES = Set.of("SCHEDULED", "DEPARTED", "ARRIVED", "RETURN_DECLARED", "COMPLETED", "CANCELLED", "MISSED");
    static final Set<String> STOP_STATUSES = Set.of("ARRIVED", "COMPLETED", "FAILED", "SKIPPED");
    static final Set<String> VEHICLE_STATUSES = Set.of("AVAILABLE", "ON_TRIP", "MAINTENANCE", "IMMOBILIZED", "RETIRED");

    /** Un changement à publier. */
    public sealed interface Change permits MissionChange, StopChange, VehicleChange {}

    /**
     * Statut d'une mission ; {@code interrupted} nul = état d'interruption lu sur le trajet, sinon
     * interruption ({@code true}) ou reprise ({@code false}) signalée par ce changement.
     */
    public record MissionChange(UUID tripId, String previousStatus, String status, Boolean interrupted,
                                String reason) implements Change {}

    /** Arrêt d'une mission ({@code at} en heure locale, comme fleet.trip_stops). */
    public record StopChange(UUID tripId, UUID stopId, int sequence, String status, LocalDateTime at,
                             String failureReason) implements Change {}

    /** Statut d'un véhicule. */
    public record VehicleChange(UUID vehicleId, String previousStatus, String status, String reason) implements Change {}

    record TripContext(String code, UUID fleetId, UUID vehicleId, UUID driverId, boolean interrupted, UUID tenantId,
                       UUID requestId, String correlationId) {}

    record VehicleContext(UUID fleetId, String licensePlate, UUID tenantId) {}

    /** Clé de la liste des changements en attente, liée à la transaction en cours. */
    private static final Object PENDING_KEY = new Object();

    private final IntegrationEventPort port;
    private final DatabaseClient db;
    private final MissionReferenceStore references;
    /** File des lots à publier, traitée un lot à la fois (ordre des événements d'un même objet). */
    private final Sinks.Many<List<Change>> queue;

    /** Au-delà, les lots en attente (Kafka très lent ou absent) sont abandonnés et journalisés. */
    static final int QUEUE_CAPACITY = 4096;

    @Autowired
    public IntegrationEventRecorder(IntegrationEventPort port, DatabaseClient db, MissionReferenceStore references) {
        this.port = port;
        this.db = db;
        this.references = references;
        if (port == null) {
            this.queue = null;
        } else {
            this.queue = Sinks.many().unicast().onBackpressureBuffer(Queues.<List<Change>>get(QUEUE_CAPACITY).get());
            this.queue.asFlux()
                    .concatMap(batch -> publish(batch).onErrorResume(e -> {
                        log.warn("Événements d'intégration non publiés : {}", e.toString());
                        return Mono.empty();
                    }), 1)
                    .subscribe();
        }
    }

    /** Enregistreur inactif (tests, outils) : n'enregistre ni ne publie rien. */
    public static IntegrationEventRecorder disabled() {
        return new IntegrationEventRecorder(null, null, null);
    }

    // ── API des services ────────────────────────────────────────────────────

    public Mono<Void> missionStatusChanged(UUID tripId, String previousStatus, String status, String reason) {
        return record(List.of(new MissionChange(tripId, previousStatus, status, null, reason)));
    }

    /** Mission interrompue par un incident (le statut ne change pas). */
    public Mono<Void> missionInterrupted(UUID tripId, String status, UUID incidentId) {
        return record(List.of(new MissionChange(tripId, status, status, Boolean.TRUE, idOrNull(incidentId))));
    }

    /** Mission reprise après une interruption (véhicule de remplacement ou incident résolu). */
    public Mono<Void> missionResumed(UUID tripId, String status, UUID incidentId) {
        return record(List.of(new MissionChange(tripId, status, status, Boolean.FALSE, idOrNull(incidentId))));
    }

    public Mono<Void> stopUpdated(UUID tripId, UUID stopId, Integer sequence, String status, LocalDateTime at,
                                  String failureReason) {
        return record(List.of(new StopChange(tripId, stopId, sequence != null ? sequence : 0, status, at, failureReason)));
    }

    public Mono<Void> vehicleStatusChanged(UUID vehicleId, String previousStatus, String status, String reason) {
        return record(List.of(new VehicleChange(vehicleId, previousStatus, status, reason)));
    }

    /**
     * Enregistre des changements : publiés après la validation de la transaction en cours, ou
     * aussitôt s'il n'y en a pas. Ne propage jamais d'erreur.
     */
    public Mono<Void> record(Collection<? extends Change> changes) {
        if (port == null || changes == null) return Mono.empty();
        List<Change> relevant = changes.stream().filter(IntegrationEventRecorder::relevant).map(c -> (Change) c).toList();
        if (relevant.isEmpty()) return Mono.empty();
        return TransactionSynchronizationManager.forCurrentTransaction()
                .filter(TransactionSynchronizationManager::isSynchronizationActive)
                .map(tsm -> {
                    pending(tsm).addAll(relevant);
                    return Boolean.TRUE;
                })
                .onErrorResume(NoTransactionException.class, e -> Mono.empty())
                .switchIfEmpty(Mono.fromSupplier(() -> {
                    dispatch(relevant);
                    return Boolean.TRUE;
                }))
                .onErrorResume(e -> {
                    log.warn("Événements d'intégration ignorés : {}", e.toString());
                    return Mono.empty();
                })
                .then();
    }

    static boolean relevant(Change change) {
        return switch (change) {
            case MissionChange m -> m.tripId() != null && MISSION_STATUSES.contains(m.status())
                    && MISSION_STATUSES.contains(m.previousStatus())
                    && (m.interrupted() != null || !m.previousStatus().equals(m.status()));
            case StopChange s -> s.tripId() != null && s.stopId() != null && STOP_STATUSES.contains(s.status());
            case VehicleChange v -> v.vehicleId() != null && VEHICLE_STATUSES.contains(v.status())
                    && VEHICLE_STATUSES.contains(v.previousStatus()) && !v.previousStatus().equals(v.status());
        };
    }

    private List<Change> pending(TransactionSynchronizationManager tsm) {
        Pending pending = (Pending) tsm.getResource(PENDING_KEY);
        if (pending == null) {
            pending = new Pending(tsm);
            tsm.bindResource(PENDING_KEY, pending);
            tsm.registerSynchronization(pending);
        }
        return pending.changes;
    }

    /** Changements d'une transaction : publiés à sa validation, abandonnés si elle est annulée. */
    private final class Pending implements TransactionSynchronization {
        private final TransactionSynchronizationManager tsm;
        private final List<Change> changes = Collections.synchronizedList(new ArrayList<>());

        Pending(TransactionSynchronizationManager tsm) {
            this.tsm = tsm;
        }

        @Override
        public Mono<Void> afterCommit() {
            return Mono.fromRunnable(() -> {
                List<Change> committed;
                synchronized (changes) {
                    committed = List.copyOf(changes);
                }
                dispatch(committed);
            });
        }

        @Override
        public Mono<Void> afterCompletion(int status) {
            return Mono.fromRunnable(() -> tsm.unbindResourceIfPossible(PENDING_KEY));
        }
    }

    /** Publication en tâche de fond, à la suite des lots précédents : l'appelant n'attend pas Kafka. */
    synchronized void dispatch(List<Change> changes) {
        Sinks.EmitResult result = queue.tryEmitNext(changes);
        if (result.isFailure()) {
            log.warn("File des événements d'intégration pleine ou fermée ({}), {} événement(s) abandonné(s)",
                    result, changes.size());
        }
    }

    // ── Publication ─────────────────────────────────────────────────────────

    /** Lit le contexte des changements (requêtes groupées) puis les publie dans l'ordre. */
    Mono<Void> publish(List<Change> changes) {
        if (changes.isEmpty()) return Mono.empty();
        Set<UUID> tripIds = new LinkedHashSet<>();
        Set<UUID> missionIds = new LinkedHashSet<>();
        Set<UUID> stopIds = new LinkedHashSet<>();
        Set<UUID> vehicleIds = new LinkedHashSet<>();
        for (Change c : changes) {
            switch (c) {
                case MissionChange m -> {
                    tripIds.add(m.tripId());
                    missionIds.add(m.tripId());
                }
                case StopChange s -> {
                    tripIds.add(s.tripId());
                    stopIds.add(s.stopId());
                }
                case VehicleChange v -> vehicleIds.add(v.vehicleId());
            }
        }
        return Mono.zip(trips(tripIds), references.forMissions(missionIds), stopReferences(stopIds), vehicles(vehicleIds))
                .flatMapMany(ctx -> Flux.fromIterable(changes).concatMap(c -> publishOne(c, ctx.getT1(), ctx.getT2(),
                        ctx.getT3(), ctx.getT4())))
                .then()
                .onErrorResume(e -> {
                    log.warn("Contexte des événements d'intégration illisible, {} événement(s) non publié(s) : {}",
                            changes.size(), e.toString());
                    return Mono.empty();
                });
    }

    private Mono<Void> publishOne(Change change, Map<UUID, TripContext> trips,
                                  Map<UUID, List<ExternalReference>> missionRefs,
                                  Map<UUID, List<ExternalReference>> stopRefs, Map<UUID, VehicleContext> vehicles) {
        Mono<Void> send = switch (change) {
            case MissionChange m -> {
                TripContext t = trips.get(m.tripId());
                yield t == null ? Mono.empty() : port.missionStatusChanged(new IntegrationEventPort.MissionStatusChanged(
                        m.tripId(), t.code(), t.fleetId(), t.vehicleId(), t.driverId(), m.previousStatus(), m.status(),
                        m.interrupted() != null ? m.interrupted() : t.interrupted(), m.reason(), t.requestId(),
                        missionRefs.getOrDefault(m.tripId(), List.of()), t.tenantId(), t.correlationId()));
            }
            case StopChange s -> {
                TripContext t = trips.get(s.tripId());
                yield t == null ? Mono.empty() : port.missionStopUpdated(new IntegrationEventPort.MissionStopUpdated(
                        s.tripId(), s.stopId(), s.sequence(), s.status(), instant(s.at()), s.failureReason(),
                        stopRefs.getOrDefault(s.stopId(), List.of()), t.tenantId(), t.correlationId()));
            }
            case VehicleChange v -> {
                VehicleContext ctx = vehicles.get(v.vehicleId());
                yield ctx == null ? Mono.empty() : port.vehicleStatusChanged(new IntegrationEventPort.VehicleStatusChanged(
                        v.vehicleId(), ctx.fleetId(), ctx.licensePlate(), v.previousStatus(), v.status(), v.reason(),
                        ctx.tenantId()));
            }
        };
        return Mono.defer(() -> send).onErrorResume(e -> {
            log.warn("Événement d'intégration non publié ({}) : {}", change, e.toString());
            return Mono.empty();
        });
    }

    private Mono<Map<UUID, TripContext>> trips(Set<UUID> ids) {
        if (ids.isEmpty()) return Mono.just(Map.of());
        return db.sql("""
                        SELECT t.id, t.trip_code, t.fleet_id, t.vehicle_id, t.driver_id,
                               (t.interrupted_at IS NOT NULL
                                AND (t.resumed_at IS NULL OR t.resumed_at < t.interrupted_at)) AS interrupted,
                               f.company_id, r.id AS request_id, r.correlation_id
                        FROM fleet.trips t
                        LEFT JOIN fleet.fleets f ON f.id = t.fleet_id
                        LEFT JOIN LATERAL (SELECT ar.id, ar.correlation_id FROM fleet.integration_assignment_requests ar
                                           WHERE ar.trip_id = t.id ORDER BY ar.created_at DESC LIMIT 1) r ON TRUE
                        WHERE t.id = ANY(:ids)
                        """)
                .bind("ids", ids.toArray(UUID[]::new))
                .map(r -> Map.entry(r.get("id", UUID.class), new TripContext(r.get("trip_code", String.class),
                        r.get("fleet_id", UUID.class), r.get("vehicle_id", UUID.class), r.get("driver_id", UUID.class),
                        Boolean.TRUE.equals(r.get("interrupted", Boolean.class)), r.get("company_id", UUID.class),
                        r.get("request_id", UUID.class), r.get("correlation_id", String.class))))
                .all()
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    private Mono<Map<UUID, List<ExternalReference>>> stopReferences(Set<UUID> stopIds) {
        if (stopIds.isEmpty()) return Mono.just(Map.of());
        return db.sql("""
                        SELECT stop_id, system, ref_type, ref_id FROM fleet.integration_external_references
                        WHERE stop_id = ANY(:stops) ORDER BY created_at, id
                        """)
                .bind("stops", stopIds.toArray(UUID[]::new))
                .map(r -> Map.entry(r.get("stop_id", UUID.class), new ExternalReference(r.get("system", String.class),
                        r.get("ref_type", String.class), r.get("ref_id", String.class))))
                .all()
                .collect(HashMap::new, (Map<UUID, List<ExternalReference>> m, Map.Entry<UUID, ExternalReference> e) ->
                        m.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(e.getValue()));
    }

    private Mono<Map<UUID, VehicleContext>> vehicles(Set<UUID> ids) {
        if (ids.isEmpty()) return Mono.just(Map.of());
        return db.sql("""
                        SELECT v.id, v.fleet_id, v.license_plate, f.company_id
                        FROM fleet.vehicles v LEFT JOIN fleet.fleets f ON f.id = v.fleet_id
                        WHERE v.id = ANY(:ids)
                        """)
                .bind("ids", ids.toArray(UUID[]::new))
                .map(r -> Map.entry(r.get("id", UUID.class), new VehicleContext(r.get("fleet_id", UUID.class),
                        r.get("license_plate", String.class), r.get("company_id", UUID.class))))
                .all()
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    private static Instant instant(LocalDateTime t) {
        return t == null ? null : t.atZone(IntegrationApiService.ZONE).toInstant();
    }

    private static String idOrNull(UUID id) {
        return id != null ? id.toString() : null;
    }
}
