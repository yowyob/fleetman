package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.model.FleetZone;
import com.yowyob.fleet.domain.model.GeofenceAlert;
import com.yowyob.fleet.domain.model.GeofenceZonePlan;
import com.yowyob.fleet.domain.ports.out.FleetZonePersistencePort;
import com.yowyob.fleet.domain.ports.out.GeofencePlatformPort;
import com.yowyob.fleet.domain.ports.out.GeofencePlatformPort.EnrolledObject;
import com.yowyob.fleet.domain.ports.out.GeofenceTrackingPersistencePort;
import com.yowyob.fleet.domain.ports.out.GeofenceTrackingPersistencePort.VehicleContext;
import com.yowyob.fleet.domain.ports.out.GeofenceTrackingPersistencePort.VehicleLink;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Suivi Geofence (inscription au premier point, zones, positions) et réception des alertes. */
class GeofenceTrackingServiceTest {

    private static final UUID VEHICLE = UUID.randomUUID();
    private static final UUID FLEET = UUID.randomUUID();
    private static final Instant AT = Instant.parse("2026-12-11T10:00:00Z");

    GeofencePlatformPort platform = Reactive.mock(GeofencePlatformPort.class);
    GeofenceTrackingPersistencePort store = Reactive.mock(GeofenceTrackingPersistencePort.class);
    FleetZonePersistencePort zones = Reactive.mock(FleetZonePersistencePort.class);
    AccessScopeService access = Reactive.mock(AccessScopeService.class);
    AppNotifier notifier = Reactive.mock(AppNotifier.class);

    GeofenceTrackingService tracking;
    GeofenceAlertService alerts;

    @BeforeEach
    void setUp() {
        tracking = new GeofenceTrackingService(platform, store, zones, access);
        alerts = new GeofenceAlertService(platform, store, zones, access, notifier);
        when(platform.enabled()).thenReturn(true);
        when(platform.externalIdFor(VEHICLE)).thenReturn("fleetman-test:" + VEHICLE);
        when(platform.speedParameterName()).thenReturn("Vitesse");
        when(platform.applyZones(anyString(), anyString(), any())).thenReturn(Mono.empty());
        when(platform.sendPosition(any(), anyDouble(), anyDouble(), any(), any())).thenReturn(Mono.empty());
        when(store.recordPush(any(), any(), any())).thenReturn(Mono.empty());
        when(store.markZonesSynced(any(), any())).thenReturn(Mono.empty());
    }

    private static VehicleLink link(boolean dirty, UUID syncedFleet, String deviceKey) {
        return new VehicleLink(VEHICLE, "obj-1", deviceKey, "gps-1", "speed-1", syncedFleet, dirty, null, null, null);
    }

    private static FleetZone depot() {
        return new FleetZone(UUID.randomUUID(), FLEET, null, "Dépôt", FleetZone.Shape.CIRCLE, 4.07, 9.66, 800.0, List.of(),
                FleetZone.AlertOn.EXIT, true, LocalDateTime.now(), null);
    }

    @Test
    void first_point_enrolls_the_vehicle_applies_fleet_zones_then_sends_the_position() {
        when(store.findLink(VEHICLE)).thenReturn(Mono.empty());
        when(store.vehicleContext(VEHICLE)).thenReturn(Mono.just(new VehicleContext(VEHICLE, "LT-123-AB", FLEET)));
        when(platform.enroll("fleetman-test:" + VEHICLE, "LT-123-AB"))
                .thenReturn(Mono.just(new EnrolledObject("obj-1", "dev_x", "gps-1", "speed-1")));
        when(store.insertLink(any())).thenReturn(Mono.just(true));
        when(zones.findByFleet(FLEET)).thenReturn(Flux.just(depot()));

        tracking.onPosition(VEHICLE, FLEET, 4.07, 9.66, 42.0, AT).block();

        ArgumentCaptor<GeofenceZonePlan> plan = ArgumentCaptor.forClass(GeofenceZonePlan.class);
        verify(platform).applyZones(eq("obj-1"), eq("gps-1"), plan.capture());
        assertEquals("Dépôt", plan.getValue().circles().get(0).name());
        verify(store).markZonesSynced(VEHICLE, FLEET);
        verify(platform).sendPosition(eq(new EnrolledObject("obj-1", "dev_x", "gps-1", "speed-1")), eq(4.07), eq(9.66), eq(42.0), eq(AT));
        verify(store).recordPush(VEHICLE, AT, null);
    }

    @Test
    void zones_are_not_resent_when_up_to_date() {
        when(store.findLink(VEHICLE)).thenReturn(Mono.just(link(false, FLEET, "dev_x")));

        tracking.onPosition(VEHICLE, FLEET, 4.07, 9.66, null, AT).block();

        verify(platform, never()).applyZones(anyString(), anyString(), any());
        verify(platform).sendPosition(any(), eq(4.07), eq(9.66), isNull(), eq(AT));
    }

    @Test
    void vehicle_moved_to_another_fleet_gets_the_new_fleet_zones() {
        UUID other = UUID.randomUUID();
        when(store.findLink(VEHICLE)).thenReturn(Mono.just(link(false, other, "dev_x")));

        tracking.onPosition(VEHICLE, FLEET, 4.07, 9.66, null, AT).block();

        verify(platform).applyZones(eq("obj-1"), eq("gps-1"), any());
        verify(store).markZonesSynced(VEHICLE, FLEET);
    }

    @Test
    void geofence_failure_is_recorded_never_thrown() {
        when(store.findLink(VEHICLE)).thenReturn(Mono.just(link(false, FLEET, "dev_x")));
        when(platform.sendPosition(any(), anyDouble(), anyDouble(), any(), any()))
                .thenReturn(Mono.error(new RuntimeException("HTTP 503")));

        tracking.onPosition(VEHICLE, FLEET, 4.07, 9.66, null, AT).block();

        verify(store).recordPush(VEHICLE, null, "Position : HTTP 503");
    }

    @Test
    void unreadable_device_key_re_enrolls_the_vehicle() {
        when(store.findLink(VEHICLE)).thenReturn(Mono.just(link(false, FLEET, null)), Mono.empty());
        when(platform.deleteObject("obj-1")).thenReturn(Mono.empty());
        when(store.deleteLink(VEHICLE)).thenReturn(Mono.empty());
        when(store.vehicleContext(VEHICLE)).thenReturn(Mono.just(new VehicleContext(VEHICLE, "LT-1", FLEET)));
        when(platform.enroll(anyString(), anyString())).thenReturn(Mono.just(new EnrolledObject("obj-2", "dev_y", "gps-2", null)));
        when(store.insertLink(any())).thenReturn(Mono.just(true));

        tracking.onPosition(VEHICLE, FLEET, 4.07, 9.66, null, AT).block();

        verify(platform).deleteObject("obj-1");
        verify(platform).sendPosition(eq(new EnrolledObject("obj-2", "dev_y", "gps-2", null)), anyDouble(), anyDouble(), any(), any());
    }

    @Test
    void nothing_happens_when_geofence_is_disabled() {
        when(platform.enabled()).thenReturn(false);
        tracking.onPosition(VEHICLE, FLEET, 4.07, 9.66, null, AT).block();
        verify(store, never()).findLink(any());
    }

    // ── Alertes ───────────────────────────────────────────────────────────────

    private static GeofenceAlert.Remote exitAlert(String externalId) {
        return new GeofenceAlert.Remote("alert-1", "obj-1", externalId, "CIRCLE_ZONE", "Position GPS", null, "critique",
                "Object 'Position GPS' left the authorized circular zone 'Dépôt' (4712 m from centre, radius 800 m)", null, AT);
    }

    @Test
    void alert_is_stored_in_french_and_notified_to_the_fleet_manager() {
        when(platform.vehicleIdFrom("fleetman-test:" + VEHICLE)).thenReturn(Optional.of(VEHICLE));
        when(store.vehicleContext(VEHICLE)).thenReturn(Mono.just(new VehicleContext(VEHICLE, "LT-123-AB", FLEET)));
        FleetZone zone = depot();
        when(zones.findByFleet(FLEET)).thenReturn(Flux.just(zone));
        UUID trip = UUID.randomUUID();
        when(store.activeTrip(VEHICLE)).thenReturn(Mono.just(trip));
        when(store.hasSimilarSince(eq(VEHICLE), eq(GeofenceAlert.Kind.ZONE_EXIT), eq("Dépôt"), any())).thenReturn(Mono.just(false));
        when(store.insertAlert(any())).thenReturn(Mono.just(true));
        when(notifier.toFleetManager(any(), any(), anyString(), anyString(), any(), anyString(), any())).thenReturn(Mono.empty());

        assertTrue(alerts.ingest(exitAlert("fleetman-test:" + VEHICLE)).block());

        ArgumentCaptor<GeofenceAlert> saved = ArgumentCaptor.forClass(GeofenceAlert.class);
        verify(store).insertAlert(saved.capture());
        assertEquals(zone.id(), saved.getValue().zoneId());
        assertEquals(trip, saved.getValue().tripId());
        assertEquals("Le véhicule LT-123-AB est sorti de la zone « Dépôt ».", saved.getValue().message());
        verify(notifier).toFleetManager(eq(FLEET), isNull(), eq("Sortie de zone"), anyString(), any(), eq(GeofenceAlertService.EVENT), any());
    }

    @Test
    void repeated_alert_is_kept_without_notification() {
        when(platform.vehicleIdFrom(anyString())).thenReturn(Optional.of(VEHICLE));
        when(store.vehicleContext(VEHICLE)).thenReturn(Mono.just(new VehicleContext(VEHICLE, "LT-1", FLEET)));
        when(store.hasSimilarSince(any(), any(), any(), any())).thenReturn(Mono.just(true));
        when(store.insertAlert(any())).thenReturn(Mono.just(true));

        alerts.ingest(exitAlert("fleetman-test:" + VEHICLE)).block();

        ArgumentCaptor<GeofenceAlert> saved = ArgumentCaptor.forClass(GeofenceAlert.class);
        verify(store).insertAlert(saved.capture());
        assertTrue(saved.getValue().duplicate());
        verify(notifier, never()).toFleetManager(any(), any(), anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void polled_alert_is_matched_by_remote_object_and_received_once() {
        when(platform.vehicleIdFrom(any())).thenReturn(Optional.empty());
        when(store.findLinkByRemoteObject("obj-1")).thenReturn(Mono.just(link(false, FLEET, "dev_x")));
        when(store.vehicleContext(VEHICLE)).thenReturn(Mono.just(new VehicleContext(VEHICLE, "LT-1", FLEET)));
        when(store.hasSimilarSince(any(), any(), any(), any())).thenReturn(Mono.just(false));
        when(store.insertAlert(any())).thenReturn(Mono.just(false)); // déjà reçue par le webhook

        assertFalse(alerts.ingest(exitAlert(null)).block());
        verify(notifier, never()).toFleetManager(any(), any(), anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void alert_of_another_environment_is_ignored() {
        when(platform.vehicleIdFrom(anyString())).thenReturn(Optional.empty());
        when(store.findLinkByRemoteObject("obj-1")).thenReturn(Mono.empty());

        assertFalse(alerts.ingest(exitAlert("fleetman-prod:" + UUID.randomUUID())).block());
        verify(store, never()).insertAlert(any());
    }
}
