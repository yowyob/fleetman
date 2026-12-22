package com.yowyob.fleet.application.service.integration;

import com.yowyob.fleet.domain.model.ExternalReference;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.Parameter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Références externes des missions et de leurs arrêts (table fleet.integration_external_references).
 * Point d'accès commun : demandes d'affectation (références à la création de la mission), opération
 * setMissionReferences, lecture des missions et événements de mission.
 *
 * <p>Les références sont relues dans l'ordre où elles ont été posées.
 */
@Service
@RequiredArgsConstructor
public class MissionReferenceStore {

    private final DatabaseClient db;

    /**
     * Ajoute des références à une mission ({@code stopId} nul) ou à un de ses arrêts, en une seule
     * instruction. L'ordre de la liste est gardé : created_at croît d'une microseconde par référence.
     */
    public Mono<Void> add(UUID tripId, UUID stopId, UUID clientUuid, Collection<ExternalReference> refs) {
        if (refs == null || refs.isEmpty()) return Mono.empty();
        List<ExternalReference> list = List.copyOf(refs);
        return db.sql("""
                        INSERT INTO fleet.integration_external_references
                            (id, trip_id, stop_id, client_id, system, ref_type, ref_id, created_at)
                        SELECT r.id, :trip, :stop, :client, r.system, r.ref_type, r.ref_id,
                               LOCALTIMESTAMP + r.ord * INTERVAL '1 microsecond'
                        FROM unnest(:ids::uuid[], :systems::varchar[], :types::varchar[], :refs::varchar[])
                             WITH ORDINALITY AS r(id, system, ref_type, ref_id, ord)
                        """)
                .bind("trip", tripId)
                .bind("stop", Parameter.fromOrEmpty(stopId, UUID.class))
                .bind("client", clientUuid)
                .bind("ids", list.stream().map(r -> UUID.randomUUID()).toArray(UUID[]::new))
                .bind("systems", list.stream().map(ExternalReference::system).toArray(String[]::new))
                .bind("types", list.stream().map(ExternalReference::type).toArray(String[]::new))
                .bind("refs", list.stream().map(ExternalReference::id).toArray(String[]::new))
                .then();
    }

    /**
     * Remplace les références de niveau mission posées par cette application (les autres sont gardées).
     * Suppression et ajout forment une seule transaction ; deux remplacements simultanés de la même
     * application sur la même mission passent l'un après l'autre (verrou consultatif de transaction).
     */
    @Transactional
    public Mono<Void> replaceForMission(UUID tripId, UUID clientUuid, Collection<ExternalReference> refs) {
        return db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .bind("key", "integration-refs:" + tripId + ":" + clientUuid).then()
                .then(db.sql("DELETE FROM fleet.integration_external_references "
                                + "WHERE trip_id = :trip AND client_id = :client AND stop_id IS NULL")
                        .bind("trip", tripId).bind("client", clientUuid).then())
                .then(add(tripId, null, clientUuid, refs));
    }

    /**
     * Références de niveau mission, par mission (toutes applications confondues), en une requête.
     * Une même référence posée par deux applications n'apparaît qu'une fois.
     */
    public Mono<Map<UUID, List<ExternalReference>>> forMissions(Collection<UUID> tripIds) {
        if (tripIds == null || tripIds.isEmpty()) return Mono.just(Map.of());
        return db.sql("""
                        SELECT trip_id, system, ref_type, ref_id FROM fleet.integration_external_references
                        WHERE trip_id = ANY(:trips) AND stop_id IS NULL ORDER BY created_at, id
                        """)
                .bind("trips", tripIds.stream().distinct().toArray(UUID[]::new))
                .map(r -> Map.entry(r.get("trip_id", UUID.class), new ExternalReference(r.get("system", String.class),
                        r.get("ref_type", String.class), r.get("ref_id", String.class))))
                .all()
                .collect(HashMap::new, (Map<UUID, LinkedHashSet<ExternalReference>> m, Map.Entry<UUID, ExternalReference> e) ->
                        m.computeIfAbsent(e.getKey(), k -> new LinkedHashSet<>()).add(e.getValue()))
                .map(sets -> {
                    Map<UUID, List<ExternalReference>> out = new HashMap<>();
                    sets.forEach((trip, set) -> out.put(trip, new ArrayList<>(set)));
                    return out;
                });
    }

    /** Références d'un arrêt. */
    public Flux<ExternalReference> forStop(UUID stopId) {
        return db.sql("SELECT system, ref_type, ref_id FROM fleet.integration_external_references WHERE stop_id = :stop ORDER BY created_at, id")
                .bind("stop", stopId)
                .map(r -> new ExternalReference(r.get("system", String.class), r.get("ref_type", String.class),
                        r.get("ref_id", String.class)))
                .all();
    }
}
