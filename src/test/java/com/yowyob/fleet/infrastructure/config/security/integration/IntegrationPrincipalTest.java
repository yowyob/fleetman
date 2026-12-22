package com.yowyob.fleet.infrastructure.config.security.integration;

import com.yowyob.fleet.domain.exception.IntegrationException;
import com.yowyob.fleet.domain.model.IntegrationScope;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IntegrationPrincipalTest {

    private final UUID company = UUID.randomUUID();
    private final IntegrationPrincipal client = new IntegrationPrincipal(UUID.randomUUID(), "fmc_x", "App", "app",
            Set.of("fleet.read"), Set.of(company));

    @Test
    void grantedScopePasses() {
        assertThatCode(() -> client.require(IntegrationScope.FLEET_READ)).doesNotThrowAnyException();
    }

    @Test
    void missingScopeIsForbidden() {
        assertThatThrownBy(() -> client.require(IntegrationScope.INCIDENT_WRITE))
                .isInstanceOf(IntegrationException.class)
                .hasMessageContaining("incident.write");
    }

    @Test
    void companyOutsideTheAuthorisedOnesIsForbidden() {
        assertThatCode(() -> client.requireCompany(company)).doesNotThrowAnyException();
        assertThatThrownBy(() -> client.requireCompany(UUID.randomUUID())).isInstanceOf(IntegrationException.class);
        assertThatThrownBy(() -> client.requireCompany(null)).isInstanceOf(IntegrationException.class);
    }
}
