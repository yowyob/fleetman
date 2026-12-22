package com.yowyob.fleet.infrastructure.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * SSO Yowyob One ID (application.sso.*). L'identifiant et la clé du client sont ceux des appels au
 * noyau (application.kernel.client-id / api-key) : ils ne sont pas dupliqués ici.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "application.sso")
public class SsoProperties {

    /** Interrupteur général du SSO. */
    private boolean enabled = true;

    /** Portail Yowyob One ID, ex. https://auth-dev.yowyob.com. */
    private String portalUrl;

    /** Adresse de retour DÉCLARÉE au noyau pour notre client (page /auth/callback du front). */
    private String redirectUri;

    /** Racine du noyau, où se trouve /oauth2/token (sans /kernel-api). */
    private String kernelBaseUrl;

    /** Front web : retours d'erreur du départ et adresse de retour de la déconnexion. */
    private String frontUrl;

    /** Durée de vie d'une connexion en cours (Redis et cookie). */
    private Duration pendingTtl = Duration.ofMinutes(10);

    /** Nom du cookie qui lie le navigateur au parcours. */
    private String cookieName = "fleetman-sso";

    /** Attribut Secure du cookie ; vide = automatique (vrai si redirect-uri est en https). */
    private Boolean cookieSecure;

    public boolean isCookieSecureEffective() {
        if (cookieSecure != null) return cookieSecure;
        return redirectUri != null && redirectUri.startsWith("https://");
    }

    public String frontUrlOrDefault() {
        String url = frontUrl == null || frontUrl.isBlank() ? "http://localhost:3100" : frontUrl.trim();
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
