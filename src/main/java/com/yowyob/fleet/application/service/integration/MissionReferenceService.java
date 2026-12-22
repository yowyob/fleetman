package com.yowyob.fleet.application.service.integration;

import com.yowyob.fleet.domain.exception.IntegrationException;
import com.yowyob.fleet.domain.exception.MissionReferenceErrors;
import com.yowyob.fleet.domain.model.ExternalReference;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Opération setMissionReferences de l'API d'intégration : une application cliente remplace ses propres
 * références de niveau mission ; celles des autres applications sont gardées.
 *
 * <p>Permis tant que la mission n'est pas close : une mission COMPLETED, CANCELLED ou MISSED ne
 * bougera plus et n'émettra plus d'événement, ses références servent alors d'archive (409 sinon).
 */
@Service
@RequiredArgsConstructor
public class MissionReferenceService {

    /** Contrat : maxItems du tableau references. */
    public static final int MAX_REFERENCES = 200;
    /** Longueurs des colonnes de fleet.integration_external_references (078). */
    static final int MAX_SYSTEM = 80;
    static final int MAX_TYPE = 50;
    static final int MAX_ID = 200;
    static final Set<String> CLOSED = Set.of("COMPLETED", "CANCELLED", "MISSED");

    private final DatabaseClient db;
    private final MissionReferenceStore store;

    public record MissionReferences(UUID missionId, List<ExternalReference> references) {}

    /**
     * Vérifie la mission (404 inconnue, 403 hors des entreprises autorisées, 409 close), remplace les
     * références de l'application et renvoie toutes les références de niveau mission. La mission est
     * verrouillée en partage le temps de l'écriture : elle ne peut pas être clôturée entre la
     * vérification et l'écriture.
     */
    @Transactional
    public Mono<MissionReferences> replace(Set<UUID> companies, UUID clientUuid, UUID missionId,
                                           List<ExternalReference> references) {
        return Mono.fromCallable(() -> normalize(references)).flatMap(refs -> db.sql("""
                        SELECT t.status, f.company_id FROM fleet.trips t
                        LEFT JOIN fleet.fleets f ON f.id = t.fleet_id
                        WHERE t.id = :id AND t.deleted_at IS NULL
                        FOR SHARE OF t
                        """)
                .bind("id", missionId)
                .map(r -> new Mission(r.get("status", String.class), Optional.ofNullable(r.get("company_id", UUID.class))))
                .one()
                .switchIfEmpty(Mono.error(IntegrationException.notFound("Mission")))
                .flatMap(m -> {
                    if (m.company().isEmpty() || !companies.contains(m.company().get())) {
                        return Mono.error(IntegrationException.outsideCompanies());
                    }
                    if (CLOSED.contains(m.status())) return Mono.error(MissionReferenceErrors.missionClosed(m.status()));
                    return store.replaceForMission(missionId, clientUuid, refs)
                            .then(store.forMissions(List.of(missionId)))
                            .map(byTrip -> new MissionReferences(missionId, List.copyOf(byTrip.getOrDefault(missionId, List.of()))));
                }));
    }

    private record Mission(String status, Optional<UUID> company) {}

    /**
     * Valide le corps : liste présente, au plus {@value #MAX_REFERENCES} éléments, chaque champ
     * renseigné (espaces de bord retirés) et dans les longueurs de la table. Les doublons exacts ne
     * sont gardés qu'une fois, dans l'ordre d'arrivée.
     */
    static List<ExternalReference> normalize(List<ExternalReference> references) {
        if (references == null) throw MissionReferenceErrors.invalidReference("references", "liste obligatoire");
        if (references.size() > MAX_REFERENCES) throw MissionReferenceErrors.tooManyReferences(MAX_REFERENCES);
        LinkedHashSet<ExternalReference> out = new LinkedHashSet<>();
        for (int i = 0; i < references.size(); i++) {
            ExternalReference r = references.get(i);
            String at = "references[" + i + "]";
            if (r == null) throw MissionReferenceErrors.invalidReference(at, "référence obligatoire");
            out.add(new ExternalReference(field(at + ".system", r.system(), MAX_SYSTEM),
                    field(at + ".type", r.type(), MAX_TYPE), field(at + ".id", r.id(), MAX_ID)));
        }
        return new ArrayList<>(out);
    }

    private static String field(String name, String value, int max) {
        String v = value == null ? "" : value.strip();
        if (v.isEmpty()) throw MissionReferenceErrors.invalidReference(name, "valeur obligatoire");
        if (v.codePointCount(0, v.length()) > max) throw MissionReferenceErrors.invalidReference(name, max + " caractères au plus");
        return v;
    }
}
