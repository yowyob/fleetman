package com.yowyob.fleet.application.service.integration;

import com.yowyob.fleet.domain.exception.IntegrationException;
import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.testsupport.FakeDb;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MissionReferenceServiceTest {

    private static final UUID COMPANY = UUID.randomUUID();
    private static final UUID CLIENT = UUID.randomUUID();
    private static final UUID MISSION = UUID.randomUUID();

    private final FakeDb db = new FakeDb();
    private final MissionReferenceStore store = mock(MissionReferenceStore.class);
    private final MissionReferenceService service = new MissionReferenceService(db.client, store);

    private static ExternalReference ref(String system, String type, String id) {
        return new ExternalReference(system, type, id);
    }

    private static String code(Throwable e) {
        return ((IntegrationException) e).getBusinessCode();
    }

    // ── Validation ──────────────────────────────────────────────────────────

    @Test
    void normalizeTrimsAndDropsExactDuplicatesKeepingOrder() {
        List<ExternalReference> out = MissionReferenceService.normalize(List.of(
                ref(" shop ", "order", "A-1"), ref("shop", "parcel", "P-2"), ref("shop", "order", "A-1 "),
                ref("shop", "Order", "A-1")));
        assertThat(out).containsExactly(ref("shop", "order", "A-1"), ref("shop", "parcel", "P-2"),
                ref("shop", "Order", "A-1"));
    }

    @Test
    void emptyListIsAllowedToClearOwnReferences() {
        assertThat(MissionReferenceService.normalize(List.of())).isEmpty();
    }

    @Test
    void missingListIsRejected() {
        assertThatThrownBy(() -> MissionReferenceService.normalize(null))
                .isInstanceOf(IntegrationException.class).satisfies(e -> assertThat(code(e)).isEqualTo("INT_301"))
                .hasMessageContaining("references");
    }

    @Test
    void atMost200ReferencesCountedBeforeDeduplication() {
        List<ExternalReference> same = new ArrayList<>();
        for (int i = 0; i < 201; i++) same.add(ref("s", "t", "x"));
        assertThatThrownBy(() -> MissionReferenceService.normalize(same))
                .satisfies(e -> assertThat(code(e)).isEqualTo("INT_302"));
        List<ExternalReference> max = new ArrayList<>();
        for (int i = 0; i < 200; i++) max.add(ref("s", "t", "id-" + i));
        assertThat(MissionReferenceService.normalize(max)).hasSize(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"system", "type", "id"})
    void blankOrMissingFieldIsRejectedWithItsName(String field) {
        ExternalReference blank = new ExternalReference(field.equals("system") ? "  " : "s",
                field.equals("type") ? null : "t", field.equals("id") ? "" : "i");
        assertThatThrownBy(() -> MissionReferenceService.normalize(List.of(ref("s", "t", "ok"), blank)))
                .satisfies(e -> assertThat(code(e)).isEqualTo("INT_301"))
                .hasMessageContaining("references[1]." + field);
    }

    @Test
    void nullElementIsRejected() {
        assertThatThrownBy(() -> MissionReferenceService.normalize(Arrays.asList(ref("s", "t", "i"), null)))
                .hasMessageContaining("references[1]");
    }

    @Test
    void lengthsFollowTheTableColumns() {
        assertThat(MissionReferenceService.normalize(List.of(ref("s".repeat(80), "t".repeat(50), "i".repeat(200)))))
                .hasSize(1);
        assertThatThrownBy(() -> MissionReferenceService.normalize(List.of(ref("s".repeat(81), "t", "i"))))
                .hasMessageContaining("references[0].system").hasMessageContaining("80");
        assertThatThrownBy(() -> MissionReferenceService.normalize(List.of(ref("s", "t".repeat(51), "i"))))
                .hasMessageContaining("references[0].type");
        assertThatThrownBy(() -> MissionReferenceService.normalize(List.of(ref("s", "t", "i".repeat(201)))))
                .hasMessageContaining("references[0].id");
        // Les caractères hors du plan de base comptent pour un, comme dans PostgreSQL.
        assertThat(MissionReferenceService.normalize(List.of(ref("s", "t", "📦".repeat(200))))).hasSize(1);
    }

    @Test
    void errorMessagesHaveNoLongDash() {
        assertThatThrownBy(() -> MissionReferenceService.normalize(List.of(ref("", "t", "i"))))
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("—"));
    }

    // ── Mission visible et ouverte ──────────────────────────────────────────

    @Test
    void unknownMissionIs404() {
        StepVerifier.create(service.replace(Set.of(COMPANY), CLIENT, MISSION, List.of()))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("INT_005"))
                .verify();
        verify(store, never()).replaceForMission(any(), any(), any());
    }

    @Test
    void missionOfAnotherCompanyIs403() {
        db.on("FROM fleet.trips t", row("status", "SCHEDULED", "company_id", UUID.randomUUID()));
        StepVerifier.create(service.replace(Set.of(COMPANY), CLIENT, MISSION, List.of(ref("s", "t", "i"))))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("INT_004"))
                .verify();
        verify(store, never()).replaceForMission(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "CANCELLED", "MISSED"})
    void closedMissionIs409(String status) {
        db.on("FROM fleet.trips t", row("status", status, "company_id", COMPANY));
        StepVerifier.create(service.replace(Set.of(COMPANY), CLIENT, MISSION, List.of(ref("s", "t", "i"))))
                .expectErrorSatisfies(e -> {
                    assertThat(code(e)).isEqualTo("INT_303");
                    assertThat(((IntegrationException) e).getStatus().value()).isEqualTo(409);
                })
                .verify();
        verify(store, never()).replaceForMission(any(), any(), any());
    }

    @Test
    void invalidBodyFailsBeforeAnyDatabaseAccess() {
        StepVerifier.create(service.replace(Set.of(COMPANY), CLIENT, MISSION, null))
                .expectErrorSatisfies(e -> assertThat(code(e)).isEqualTo("INT_301"))
                .verify();
        assertThat(db.executed()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SCHEDULED", "DEPARTED", "ARRIVED"})
    void openMissionReplacesOwnReferencesAndAnswersAllOfThem(String status) {
        db.on("FROM fleet.trips t", row("status", status, "company_id", COMPANY));
        ExternalReference other = ref("tracker", "device", "T-9");
        when(store.replaceForMission(any(), any(), any())).thenReturn(Mono.empty());
        when(store.forMissions(List.of(MISSION))).thenReturn(Mono.just(Map.of(MISSION,
                List.of(other, ref("shop", "order", "A-1")))));

        StepVerifier.create(service.replace(Set.of(COMPANY), CLIENT, MISSION,
                        List.of(ref("shop", "order", "A-1"), ref("shop", "order", " A-1"))))
                .assertNext(out -> {
                    assertThat(out.missionId()).isEqualTo(MISSION);
                    assertThat(out.references()).containsExactly(other, ref("shop", "order", "A-1"));
                })
                .verifyComplete();
        verify(store).replaceForMission(MISSION, CLIENT, List.of(ref("shop", "order", "A-1")));
        assertThat(db.last("FROM fleet.trips t").sql()).contains("FOR SHARE OF t").contains("deleted_at IS NULL");
    }
}
