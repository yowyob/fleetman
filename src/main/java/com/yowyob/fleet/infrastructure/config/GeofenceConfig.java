package com.yowyob.fleet.infrastructure.config;

import com.yowyob.fleet.domain.ports.out.ExternalGeofencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.DisabledLegacyGeofenceAdapter;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.FakeGeofenceAdapter;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.GeofenceApiAdapter;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.GeofenceApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.GeofenceAuthClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Ancien moteur de géofencing ({@link ExternalGeofencePort}). Par défaut « off » : le géofencing
 * passe par l'API Geofence plateforme (GeofencePlatformAdapter, application.geofence-platform.*).
 * « legacy-remote » rebranche l'ancien service, « fake » le simulateur.
 */
@Configuration
public class GeofenceConfig {

    @Bean
    @ConditionalOnProperty(name = "application.external.geofence-mode", havingValue = "fake")
    public ExternalGeofencePort fakeGeofencePort() {
        return new FakeGeofenceAdapter();
    }

    @Bean
    @ConditionalOnProperty(name = "application.external.geofence-mode", havingValue = "legacy-remote")
    public ExternalGeofencePort realGeofencePort(GeofenceApiClient apiClient, GeofenceAuthClient authClient) {
        return new GeofenceApiAdapter(apiClient, authClient);
    }

    @Bean
    @ConditionalOnProperty(name = "application.external.geofence-mode", havingValue = "off", matchIfMissing = true)
    public ExternalGeofencePort disabledLegacyGeofencePort() {
        return new DisabledLegacyGeofenceAdapter();
    }
}
