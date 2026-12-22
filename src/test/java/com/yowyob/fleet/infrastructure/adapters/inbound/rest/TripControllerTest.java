package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.domain.model.TripTracking;
import com.yowyob.fleet.domain.ports.in.ManageTripUseCase;
import com.yowyob.fleet.domain.ports.in.TrackTripUseCase;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TripControllerTest {

    private final ManageTripUseCase trips = mock(ManageTripUseCase.class);
    private final TrackTripUseCase tracking = mock(TrackTripUseCase.class);
    private final UUID me = UUID.randomUUID();
    private final UUID tripId = UUID.randomUUID();
    private final WebTestClient client = ControllerClient.bind(new TripController(trips, tracking), TestAuth.manager(me));

    @Test
    void createTrip_mapsBodyToCommandWithCallerAsManager() {
        when(trips.createTrip(any())).thenReturn(Mono.empty());
        UUID vehicle = UUID.randomUUID();
        UUID driver = UUID.randomUUID();
        String body = """
                {"vehicleId":"%s","driverId":"%s","startDate":"2026-11-10","startTime":"08:30:00",
                 "departureLocation":"Yaounde","departureFuelIndex":40,
                 "details":[{"itemType":"BOX","quantity":3,"stopIndex":0}],
                 "stops":[{"stopType":"DELIVERY","location":"Douala"}]}
                """.formatted(vehicle, driver);
        client.post().uri("/api/v1/trips").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isCreated();

        ArgumentCaptor<ManageTripUseCase.CreateTripCommand> c = ArgumentCaptor.forClass(ManageTripUseCase.CreateTripCommand.class);
        verify(trips).createTrip(c.capture());
        assertEquals(vehicle, c.getValue().vehicleId());
        assertEquals(driver, c.getValue().driverId());
        assertEquals(me, c.getValue().managerId());
        assertEquals(LocalDate.of(2026, 11, 10), c.getValue().startDate());
        assertEquals(LocalTime.of(8, 30), c.getValue().startTime());
        assertEquals(1, c.getValue().details().size());
        assertEquals(3, c.getValue().details().get(0).quantity());
        assertEquals("Douala", c.getValue().stops().get(0).location());
    }

    @Test
    void createTrip_withoutDetailsOrStops_usesEmptyLists() {
        when(trips.createTrip(any())).thenReturn(Mono.empty());
        String body = """
                {"vehicleId":"%s","driverId":"%s","startDate":"2026-11-10","startTime":"08:30:00"}
                """.formatted(UUID.randomUUID(), UUID.randomUUID());
        client.post().uri("/api/v1/trips").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isCreated();
        ArgumentCaptor<ManageTripUseCase.CreateTripCommand> c = ArgumentCaptor.forClass(ManageTripUseCase.CreateTripCommand.class);
        verify(trips).createTrip(c.capture());
        assertEquals(List.of(), c.getValue().details());
        assertEquals(List.of(), c.getValue().stops());
    }

    @Test
    void createTrip_invalidBody_isRejected400WithFieldDetails() {
        String body = """
                {"driverId":"%s","startDate":"2026-11-10","startTime":"08:30:00","departureFuelIndex":-1,
                 "stops":[{"stopType":"DELIVERY","location":""}]}
                """.formatted(UUID.randomUUID());
        client.post().uri("/api/v1/trips").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.title").isEqualTo("Validation Failed")
                .jsonPath("$.fields.vehicleId").exists()
                .jsonPath("$.fields.departureFuelIndex").exists()
                .jsonPath("$.fields['stops[0].location']").exists()
                .jsonPath("$.detail").value(d -> org.junit.jupiter.api.Assertions.assertFalse(d.toString().contains("vehicleId:")));
        verifyNoInteractions(trips);
    }

    @Test
    void malformedUuidInPath_isRejected400() {
        client.get().uri("/api/v1/trips/not-a-uuid").exchange().expectStatus().isBadRequest();
        verifyNoInteractions(trips);
    }

    @Test
    void startTrip_withAndWithoutReadings() {
        when(trips.startTrip(any(), any(), any())).thenReturn(Mono.empty());
        client.post().uri("/api/v1/trips/{id}/start", tripId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"departureKmIndex\":1200,\"departureFuelIndex\":30}").exchange().expectStatus().isOk();
        ArgumentCaptor<ManageTripUseCase.StartTripCommand> c = ArgumentCaptor.forClass(ManageTripUseCase.StartTripCommand.class);
        verify(trips).startTrip(eq(tripId), c.capture(), eq(me));
        assertEquals(new BigDecimal("1200"), c.getValue().departureKmIndex());

        client.post().uri("/api/v1/trips/{id}/start", tripId).exchange().expectStatus().isOk();
        verify(trips).startTrip(eq(tripId), isNull(), eq(me));
    }

    @Test
    void registerArrival_mapsDeliveredQuantities() {
        when(trips.registerArrival(any(), any(), any())).thenReturn(Mono.empty());
        UUID detail = UUID.randomUUID();
        client.post().uri("/api/v1/trips/{id}/arrive", tripId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"arrivalLocation\":\"Douala\",\"delivered\":[{\"detailId\":\"" + detail + "\",\"deliveredQuantity\":2}]}")
                .exchange().expectStatus().isOk();
        ArgumentCaptor<ManageTripUseCase.ArrivalCommand> c = ArgumentCaptor.forClass(ManageTripUseCase.ArrivalCommand.class);
        verify(trips).registerArrival(eq(tripId), c.capture(), eq(me));
        assertEquals("Douala", c.getValue().arrivalLocation());
        assertEquals(detail, c.getValue().delivered().get(0).detailId());

        client.post().uri("/api/v1/trips/{id}/arrive", tripId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}").exchange().expectStatus().isOk();
    }

    @Test
    void registerReturn_mapsCodeAndDetailUpdates() {
        when(trips.registerReturn(any(), any())).thenReturn(Mono.empty());
        UUID detail = UUID.randomUUID();
        client.post().uri("/api/v1/trips/return").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"tripCode\":\"TRJ-2026-0001\",\"returnDate\":\"2026-11-11\",\"returnTime\":\"18:00:00\","
                        + "\"detailUpdates\":[{\"detailId\":\"" + detail + "\",\"returnQuantity\":1}]}")
                .exchange().expectStatus().isOk();
        ArgumentCaptor<ManageTripUseCase.RegisterReturnCommand> c = ArgumentCaptor.forClass(ManageTripUseCase.RegisterReturnCommand.class);
        verify(trips).registerReturn(c.capture(), eq(me));
        assertEquals("TRJ-2026-0001", c.getValue().tripCode());
        assertEquals(1, c.getValue().detailUpdates().get(0).returnQuantity());

        client.post().uri("/api/v1/trips/return").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"tripCode\":\"\"}").exchange().expectStatus().isBadRequest();
    }

    @Test
    void updateEndpoints_delegateWithCaller() {
        when(trips.updateTrip(any(), any())).thenReturn(Mono.empty());
        when(trips.updateTripVehicle(any(), any(), any())).thenReturn(Mono.empty());
        when(trips.updateTripDriver(any(), any(), any())).thenReturn(Mono.empty());
        when(trips.cancelTrip(any(), any(), any())).thenReturn(Mono.empty());
        UUID v = UUID.randomUUID();
        UUID d = UUID.randomUUID();

        client.patch().uri("/api/v1/trips/{id}", tripId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"missionObject\":\"Delivery\"}").exchange().expectStatus().isOk();
        ArgumentCaptor<ManageTripUseCase.UpdateTripCommand> c = ArgumentCaptor.forClass(ManageTripUseCase.UpdateTripCommand.class);
        verify(trips).updateTrip(eq(tripId), c.capture());
        assertEquals("Delivery", c.getValue().missionObject());

        client.patch().uri("/api/v1/trips/{id}/vehicle", tripId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"newVehicleId\":\"" + v + "\"}").exchange().expectStatus().isOk();
        verify(trips).updateTripVehicle(tripId, v, me);
        client.patch().uri("/api/v1/trips/{id}/driver", tripId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"newDriverId\":\"" + d + "\"}").exchange().expectStatus().isOk();
        verify(trips).updateTripDriver(tripId, d, me);
        client.patch().uri("/api/v1/trips/{id}/cancel", tripId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"rain\"}").exchange().expectStatus().isOk();
        verify(trips).cancelTrip(tripId, "rain", me);
        client.patch().uri("/api/v1/trips/{id}/cancel", tripId).exchange().expectStatus().isOk();
        verify(trips).cancelTrip(tripId, null, me);
    }

    @Test
    void readEndpoints_delegateWithCaller() {
        when(trips.getTripByCode(any(), any())).thenReturn(Mono.empty());
        when(trips.getOpenTrips(any())).thenReturn(Flux.empty());
        when(trips.getTripById(any(), any())).thenReturn(Mono.empty());
        when(trips.getManagerTrips(any(), any(), any(), any())).thenReturn(Flux.empty());
        when(trips.listSubmissions(any(), any())).thenReturn(Flux.empty());
        when(trips.deleteTrip(any(), any())).thenReturn(Mono.empty());
        when(trips.getMyActiveTrip(any())).thenReturn(Mono.empty());
        when(trips.getMyTripHistory(any())).thenReturn(Flux.empty());
        UUID fleet = UUID.randomUUID();

        client.get().uri("/api/v1/trips/code/TRJ-1").exchange().expectStatus().isOk();
        client.get().uri("/api/v1/trips/open").exchange().expectStatus().isOk();
        client.get().uri("/api/v1/trips/{id}", tripId).exchange().expectStatus().isOk();
        client.get().uri("/api/v1/trips?fleetId={f}&status=DEPARTED", fleet).exchange().expectStatus().isOk();
        client.get().uri("/api/v1/trips/{id}/submissions", tripId).exchange().expectStatus().isOk();
        client.delete().uri("/api/v1/trips/{id}", tripId).exchange().expectStatus().isNoContent();
        client.get().uri("/api/v1/trips/my-active").exchange().expectStatus().isOk();
        client.get().uri("/api/v1/trips/my-history").exchange().expectStatus().isOk();

        verify(trips).getTripByCode("TRJ-1", me);
        verify(trips).getOpenTrips(me);
        verify(trips).getTripById(tripId, me);
        verify(trips).getManagerTrips(me, fleet, "DEPARTED", null);
        verify(trips).listSubmissions(tripId, me);
        verify(trips).deleteTrip(tripId, me);
        verify(trips).getMyActiveTrip(me);
        verify(trips).getMyTripHistory(me);
    }

    @Test
    void submissions_submitApproveAndReject() {
        UUID sub = UUID.randomUUID();
        when(trips.submitMissionComplement(any(), any(), any())).thenReturn(Mono.just(sub));
        when(trips.approveMissionSubmission(any(), any())).thenReturn(Mono.empty());
        when(trips.rejectMissionSubmission(any(), any(), any())).thenReturn(Mono.empty());

        client.post().uri("/api/v1/trips/{id}/submissions", tripId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"changeType\":\"ADD\",\"itemType\":\"BOX\",\"quantity\":2}")
                .exchange().expectStatus().isCreated().expectBody(String.class).isEqualTo("\"" + sub + "\"");
        ArgumentCaptor<ManageTripUseCase.MissionSubmissionInput> c = ArgumentCaptor.forClass(ManageTripUseCase.MissionSubmissionInput.class);
        verify(trips).submitMissionComplement(eq(tripId), eq(me), c.capture());
        assertEquals("BOX", c.getValue().itemType());

        client.post().uri("/api/v1/trips/{id}/submissions", tripId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"changeType\":\"ADD\"}").exchange().expectStatus().isBadRequest();

        client.patch().uri("/api/v1/trips/submissions/{s}/approve", sub).exchange().expectStatus().isOk();
        verify(trips).approveMissionSubmission(sub, me);
        client.patch().uri("/api/v1/trips/submissions/{s}/reject", sub).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"wrong\"}").exchange().expectStatus().isOk();
        verify(trips).rejectMissionSubmission(sub, "wrong", me);
        client.patch().uri("/api/v1/trips/submissions/{s}/reject", sub).exchange().expectStatus().isOk();
        verify(trips).rejectMissionSubmission(sub, null, me);
    }

    @Test
    void tracking_endpointsDelegateToTrackingUseCase() {
        when(tracking.sendTelemetry(any(), any(), any(), any(), any(), any()))
                .thenReturn(Mono.just(new TripTracking.TelemetryAck(true, "ACCEPTED", null, 0)));
        when(tracking.getPositions(any(), any(), any())).thenReturn(Mono.empty());
        when(tracking.getLivePositions(any(), any())).thenReturn(Flux.empty());

        client.post().uri("/api/v1/trips/{id}/telemetry", tripId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"lat\":3.86,\"lng\":11.52,\"speed\":40}")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.accepted").isEqualTo(true);
        verify(tracking).sendTelemetry(tripId, me, 3.86, 11.52, 40.0, null);

        client.get().uri("/api/v1/trips/{id}/positions?limit=5", tripId).exchange().expectStatus().isOk();
        verify(tracking).getPositions(tripId, me, 5);
        client.get().uri("/api/v1/trips/live-positions").exchange().expectStatus().isOk();
        verify(tracking).getLivePositions(me, null);
    }

    @Test
    void businessErrorFromUseCase_isRenderedAsProblemDetail() {
        when(trips.getTripById(any(), any())).thenReturn(Mono.error(
                com.yowyob.fleet.domain.exception.AuthException.accountLocked()));
        client.get().uri("/api/v1/trips/{id}", tripId).exchange().expectStatus().isForbidden()
                .expectBody().jsonPath("$.code").isEqualTo("AUTH_002");
    }
}
