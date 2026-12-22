package com.yowyob.fleet.infrastructure.config;

import com.yowyob.fleet.infrastructure.config.security.InternalSyncCallMarker;
import com.yowyob.fleet.infrastructure.support.StubExchange;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.WebClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Bean factory methods of WebClientConfig; requests go to an in-memory exchange (no network). */
class WebClientConfigTest {

    private static final String KERNEL = "http://kernel.test/kernel-api";
    private final WebClientConfig config = new WebClientConfig();

    private ClientRequest send(WebClient client, String path) {
        StubExchange stub = new StubExchange().on("GET " + path, HttpStatus.OK, "{}");
        client.mutate().exchangeFunction(stub).build().get().uri(path).retrieve().bodyToMono(String.class).block();
        return stub.last();
    }

    @Test
    void kernelClients_carryClientIdentityAndTenantHeaders() {
        WebClient kernel = config.kernelWebClient(config.webClientBuilder(), KERNEL, "fleet-backend", "secret", "tenant-1");
        ClientRequest req = send(kernel, "/api/ping");
        assertEquals("http://kernel.test/kernel-api/api/ping", req.url().toString());
        assertEquals("fleet-backend", req.headers().getFirst("X-Client-Id"));
        assertEquals("secret", req.headers().getFirst("X-Api-Key"));
        assertEquals("tenant-1", req.headers().getFirst("X-Tenant-Id"));

        WebClient kyc = config.kernelKycWebClient(KERNEL, "fleet-backend", "secret", "tenant-1");
        assertEquals("secret", send(kyc, "/api/kyc").headers().getFirst("X-Api-Key"));
    }

    @Test
    void syncInternalClient_targetsLoopbackWithSecretMarker() {
        InternalSyncCallMarker marker = new InternalSyncCallMarker();
        ClientRequest req = send(config.syncInternalWebClient(18081, marker), "/api/v1/vehicles");
        assertEquals("127.0.0.1", req.url().getHost());
        assertEquals(18081, req.url().getPort());
        assertEquals(marker.value(), req.headers().getFirst(InternalSyncCallMarker.HEADER));
    }

    @Test
    void httpInterfaceClients_areCreated() {
        WebClient.Builder builder = config.webClientBuilder();
        assertNotNull(config.kernelAuthApiClient(KERNEL, "c", "k", "t"));
        assertNotNull(config.kernelAdminApiClient(KERNEL, "c", "k", "t"));
        assertNotNull(config.kernelOrganizationApiClient(KERNEL, "c", "k", "t"));
        assertNotNull(config.kernelResourceApiClient(KERNEL, "c", "k", "t"));
        assertNotNull(config.kernelFileApiClient(KERNEL, "c", "k", "t"));
        assertNotNull(config.kernelNotificationApiClient(KERNEL, "c", "k", "t"));
        assertNotNull(config.paymentWebClient(builder, "http://pay.test"));
        assertNotNull(config.vehicleApiClient(builder, "http://vehicle.test"));
        assertNotNull(config.authApiClient(builder, "http://auth.test"));
        assertNotNull(config.notificationApiClient(builder, "http://notif.test"));
        assertNotNull(config.geofenceApiClient("https://geofence.test"));
        assertNotNull(config.geofenceAuthClient(builder, "https://geofence.test"));
    }
}
