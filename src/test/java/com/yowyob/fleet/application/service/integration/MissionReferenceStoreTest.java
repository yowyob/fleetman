package com.yowyob.fleet.application.service.integration;

import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.testsupport.FakeDb;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.assertj.core.api.Assertions.assertThat;

class MissionReferenceStoreTest {

    private static final UUID TRIP = UUID.randomUUID();
    private static final UUID CLIENT = UUID.randomUUID();

    private final FakeDb db = new FakeDb();
    private final MissionReferenceStore store = new MissionReferenceStore(db.client);

    @Test
    void replaceDeletesOnlyThisClientsMissionLevelReferencesThenInsertsInOrder() {
        List<ExternalReference> refs = List.of(new ExternalReference("shop", "order", "A-1"),
                new ExternalReference("shop", "parcel", "P-2"));
        StepVerifier.create(store.replaceForMission(TRIP, CLIENT, refs)).verifyComplete();

        assertThat(db.executed()).hasSize(3);
        assertThat(db.executed().get(0).sql()).contains("pg_advisory_xact_lock");
        assertThat((String) db.executed().get(0).bindings().get("key")).contains(TRIP.toString()).contains(CLIENT.toString());

        FakeDb.Executed delete = db.executed().get(1);
        // Les références des autres applications (autre client_id) et celles des arrêts sont gardées.
        assertThat(delete.sql()).contains("DELETE").contains("client_id = :client").contains("stop_id IS NULL");
        assertThat(delete.bindings()).containsEntry("trip", TRIP).containsEntry("client", CLIENT);

        FakeDb.Executed insert = db.executed().get(2);
        assertThat(insert.sql()).contains("INSERT").contains("WITH ORDINALITY");
        assertThat(insert.bindings()).containsEntry("trip", TRIP).containsEntry("client", CLIENT);
        assertThat((String[]) insert.bindings().get("systems")).containsExactly("shop", "shop");
        assertThat((String[]) insert.bindings().get("types")).containsExactly("order", "parcel");
        assertThat((String[]) insert.bindings().get("refs")).containsExactly("A-1", "P-2");
        assertThat((UUID[]) insert.bindings().get("ids")).hasSize(2).doesNotHaveDuplicates();
    }

    @Test
    void replaceWithEmptyListOnlyDeletes() {
        StepVerifier.create(store.replaceForMission(TRIP, CLIENT, List.of())).verifyComplete();
        assertThat(db.ran("DELETE")).isTrue();
        assertThat(db.ran("INSERT")).isFalse();
    }

    @Test
    void forMissionsGroupsByMissionInOneQueryAndHidesCrossApplicationDuplicates() {
        UUID other = UUID.randomUUID();
        db.on("integration_external_references",
                row("trip_id", TRIP, "system", "shop", "ref_type", "order", "ref_id", "A-1"),
                row("trip_id", other, "system", "tracker", "ref_type", "device", "ref_id", "T-9"),
                row("trip_id", TRIP, "system", "shop", "ref_type", "order", "ref_id", "A-1"),
                row("trip_id", TRIP, "system", "tracker", "ref_type", "device", "ref_id", "T-9"));

        StepVerifier.create(store.forMissions(List.of(TRIP, other, TRIP)))
                .assertNext(map -> {
                    assertThat(map.get(TRIP)).containsExactly(new ExternalReference("shop", "order", "A-1"),
                            new ExternalReference("tracker", "device", "T-9"));
                    assertThat(map.get(other)).containsExactly(new ExternalReference("tracker", "device", "T-9"));
                })
                .verifyComplete();
        assertThat(db.count("integration_external_references")).isEqualTo(1);
        assertThat((UUID[]) db.last("integration_external_references").bindings().get("trips")).containsExactly(TRIP, other);
    }

    @Test
    void forMissionsWithoutIdsSkipsTheDatabase() {
        StepVerifier.create(store.forMissions(List.of())).assertNext(m -> assertThat(m).isEmpty()).verifyComplete();
        assertThat(db.executed()).isEmpty();
    }
}
