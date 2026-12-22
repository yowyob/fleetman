package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.domain.exception.GeofenceException;
import com.yowyob.fleet.domain.model.GeofenceAlert;
import com.yowyob.fleet.domain.ports.in.GeofenceAlertsUseCase;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.GeofenceDeviceKeyCipher;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Webhook Geofence (signature, lecture du corps) et chiffrement des clés de dispositif. */
class GeofenceWebhookControllerTest {

    private static final String SECRET = "s3cr3t";
    private static final String BODY = """
            {"alertId":"a-1","objetId":"o-1","identifiantUtilisateur":"fleetman-dev:v","typeRegle":"POLYGON_ZONE",\
            "parametre":"Position GPS","severite":"critique","message":"Object 'Position GPS' left the authorized polygon zone 'Zone Douala'",\
            "valeurDeclenchante":"4.3,9.7","createdAt":"2026-12-11T09:13:22.242699785Z"}""";

    GeofenceAlertsUseCase alerts = Reactive.mock(GeofenceAlertsUseCase.class);
    GeofenceWebhookController controller = new GeofenceWebhookController(alerts, SECRET);

    private static String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void signed_alert_is_parsed_and_ingested() throws Exception {
        when(alerts.ingest(any())).thenReturn(Mono.just(true));

        var res = controller.receive(BODY, sign(BODY), "alert.raised").block();

        assertEquals(200, res.getStatusCode().value());
        ArgumentCaptor<GeofenceAlert.Remote> r = ArgumentCaptor.forClass(GeofenceAlert.Remote.class);
        verify(alerts).ingest(r.capture());
        assertEquals("a-1", r.getValue().remoteAlertId());
        assertEquals("fleetman-dev:v", r.getValue().externalId());
        assertEquals("POLYGON_ZONE", r.getValue().ruleType());
        assertEquals("Position GPS", r.getValue().parameterName());
        assertEquals(java.time.Instant.parse("2026-12-11T09:13:22.242699785Z"), r.getValue().occurredAt());
    }

    @Test
    void bad_or_missing_signature_is_refused() {
        assertThrows(GeofenceException.class, () -> controller.receive(BODY, "sha256=00", "alert.raised").block());
        assertThrows(GeofenceException.class, () -> controller.receive(BODY, null, "alert.raised").block());
        verify(alerts, never()).ingest(any());
    }

    @Test
    void other_events_are_acknowledged_without_ingestion() throws Exception {
        var res = controller.receive("{}", sign("{}"), "webhook.test").block();
        assertEquals(200, res.getStatusCode().value());
        verify(alerts, never()).ingest(any());
    }

    @Test
    void webhook_without_secret_is_unavailable() {
        var res = new GeofenceWebhookController(alerts, "").receive(BODY, "sha256=x", "alert.raised").block();
        assertEquals(503, res.getStatusCode().value());
    }

    @Test
    void device_key_round_trip_and_unreadable_with_another_secret() {
        GeofenceDeviceKeyCipher cipher = new GeofenceDeviceKeyCipher("secret-a", "");
        String stored = cipher.encrypt("dev_abc123");
        assertNotEquals("dev_abc123", stored);
        assertEquals("dev_abc123", cipher.decrypt(stored));
        assertNull(new GeofenceDeviceKeyCipher("secret-b", "").decrypt(stored));
    }
}
