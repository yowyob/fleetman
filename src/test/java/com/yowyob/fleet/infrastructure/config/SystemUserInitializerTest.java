package com.yowyob.fleet.infrastructure.config;

import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.GeofenceAuthClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SystemUserInitializerTest {

    private final KernelTokenHolder tokens = mock(KernelTokenHolder.class);
    private final GeofenceAuthClient geofence = mock(GeofenceAuthClient.class);

    private SystemUserInitializer initializer(boolean geofenceEnabled) {
        SystemUserInitializer i = new SystemUserInitializer(tokens, geofence);
        ReflectionTestUtils.setField(i, "username", "fleet-system");
        ReflectionTestUtils.setField(i, "password", "pw");
        ReflectionTestUtils.setField(i, "geofenceEnabled", geofenceEnabled);
        return i;
    }

    private static WebClientResponseException conflict() {
        return WebClientResponseException.create(409, "Conflict", new HttpHeaders(), new byte[0], null);
    }

    @Test
    void geofenceDisabled_onlyChecksKernelLogin() {
        when(tokens.getValidAccessToken()).thenReturn(Mono.error(new IllegalStateException("bad password")));
        initializer(false).initSystemUser();
        verify(tokens).getValidAccessToken();
        verify(geofence, never()).login(any());
    }

    @Test
    void geofenceLoginSuccess_needsNoRegistration() {
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("t"));
        when(geofence.login(any())).thenReturn(Mono.just(Map.of("token", "g")));
        initializer(true).initSystemUser();
        verify(geofence, never()).register(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void geofenceLoginFailure_registersSystemUserRetryingOnConflictUpToThreeTimes() {
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("t"));
        when(geofence.login(any())).thenReturn(Mono.error(new IllegalStateException("401")));
        when(geofence.register(any())).thenReturn(Mono.error(conflict()), Mono.error(new IllegalStateException("HTTP 409")),
                Mono.error(conflict()));
        initializer(true).initSystemUser();

        ArgumentCaptor<Map<String, Object>> req = ArgumentCaptor.forClass(Map.class);
        verify(geofence, times(3)).register(req.capture());
        assertEquals("fleet-system1@yowyob.com", req.getAllValues().get(0).get("email"));
        assertEquals("fleet-system3@yowyob.com", req.getAllValues().get(2).get("email"));
        assertTrue(req.getAllValues().get(0).get("phoneNumber").toString().startsWith("+2376"));
    }

    @Test
    void registrationStopsOnNonConflictError() {
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("t"));
        when(geofence.login(any())).thenReturn(Mono.error(new IllegalStateException("401")));
        when(geofence.register(any())).thenReturn(Mono.error(new IllegalStateException("500")));
        initializer(true).initSystemUser();
        verify(geofence, times(1)).register(any());
    }
}
