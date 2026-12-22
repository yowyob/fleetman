package com.yowyob.fleet.application.service.integration;

import com.yowyob.fleet.application.service.KpiService;
import com.yowyob.fleet.application.service.TripAvailabilityService;
import com.yowyob.fleet.domain.model.ExternalReference;
import com.yowyob.fleet.domain.ports.in.ManageIncidentUseCase;
import com.yowyob.fleet.testsupport.FakeDb;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** getMission / listMissions : références externes et demande d'affectation d'origine, en une requête par page. */
class IntegrationMissionReadTest {

    private static final UUID COMPANY = UUID.randomUUID();
    private static final UUID FLEET = UUID.randomUUID();
    private static final UUID M1 = UUID.randomUUID();
    private static final UUID M2 = UUID.randomUUID();
    private static final UUID REQUEST = UUID.randomUUID();

    private final FakeDb db = new FakeDb();
    private final IntegrationApiService api = new IntegrationApiService(db.client, mock(TripAvailabilityService.class),
            mock(ManageIncidentUseCase.class), mock(KpiService.class), new MissionReferenceStore(db.client));

    private static Map<String, Object> mission(UUID id, String code) {
        return row("id", id, "trip_code", code, "fleet_id", FLEET, "vehicle_id", null, "license_plate", null,
                "driver_id", null, "status", "SCHEDULED", "interrupted_at", null, "resumed_at", null,
                "mission_object", "Livraison", "start_date", LocalDate.of(2026, 11, 25), "start_time", LocalTime.of(8, 0),
                "scheduled_return_datetime", LocalDateTime.of(2026, 11, 25, 12, 0), "departure_registered_at", null,
                "arrived_at", null, "return_registered_at", null, "distance", null, "total", 2L);
    }

    private void seed() {
        db.on("FROM fleet.trips t", mission(M1, "TRJ-1"), mission(M2, "TRJ-2"));
        db.on("fleet.trip_stops", row("id", UUID.randomUUID(), "trip_id", M1, "sequence", 1, "stop_type", "DELIVERY",
                "location", "Akwa", "planned_arrival", null, "status", "PENDING", "arrived_at", null,
                "completed_at", null, "failure_reason", null));
        db.on("integration_external_references",
                row("trip_id", M1, "system", "shop", "ref_type", "order", "ref_id", "A-1"),
                row("trip_id", M1, "system", "tracker", "ref_type", "device", "ref_id", "T-9"));
        db.on("integration_assignment_requests", row("trip_id", M1, "id", REQUEST));
    }

    @Test
    void getMissionCarriesReferencesAndAssignmentRequest() {
        seed();
        StepVerifier.create(api.mission(Set.of(COMPANY), M1))
                .assertNext(m -> {
                    assertThat(m.references()).containsExactly(new ExternalReference("shop", "order", "A-1"),
                            new ExternalReference("tracker", "device", "T-9"));
                    assertThat(m.assignmentRequestId()).isEqualTo(REQUEST);
                    assertThat(m.stops()).hasSize(1);
                })
                .verifyComplete();
    }

    @Test
    void listMissionsLoadsReferencesOncePerPage() {
        seed();
        StepVerifier.create(api.missions(Set.of(COMPANY), null, null, null, null, 0, 50))
                .assertNext(page -> {
                    assertThat(page.items()).hasSize(2);
                    assertThat(page.items().get(0).references()).hasSize(2);
                    assertThat(page.items().get(0).assignmentRequestId()).isEqualTo(REQUEST);
                    assertThat(page.items().get(1).references()).isEmpty();
                    assertThat(page.items().get(1).assignmentRequestId()).isNull();
                })
                .verifyComplete();
        assertThat(db.count("integration_external_references")).isEqualTo(1);
        assertThat(db.count("integration_assignment_requests")).isEqualTo(1);
        assertThat((UUID[]) db.last("integration_external_references").bindings().get("trips")).containsExactly(M1, M2);
        assertThat(db.last("integration_assignment_requests").sql()).contains("DISTINCT ON (trip_id)");
    }
}
