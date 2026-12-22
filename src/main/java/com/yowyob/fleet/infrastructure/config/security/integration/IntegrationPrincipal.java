package com.yowyob.fleet.infrastructure.config.security.integration;

import com.yowyob.fleet.domain.exception.IntegrationException;
import com.yowyob.fleet.domain.model.IntegrationScope;

import java.util.Set;
import java.util.UUID;

/**
 * Application cliente authentifiée sur l'API d'intégration. Les entreprises sont relues en base à
 * chaque requête : retirer une autorisation ou révoquer l'application prend effet immédiatement.
 */
public record IntegrationPrincipal(UUID id, String clientId, String name, String systemName,
                                   Set<String> scopes, Set<UUID> companyIds) {

    public void require(IntegrationScope scope) {
        if (!scopes.contains(scope.value())) {
            throw IntegrationException.missingScope(scope.value());
        }
    }

    public void requireCompany(UUID companyId) {
        if (companyId == null || !companyIds.contains(companyId)) {
            throw IntegrationException.outsideCompanies();
        }
    }
}
