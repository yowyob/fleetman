package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.SsoService;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.exception.SsoException;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.ApiResponse;
import com.yowyob.fleet.infrastructure.config.OpenApiConfig;
import com.yowyob.fleet.infrastructure.config.SsoProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * SSO Yowyob One ID (FleetMan backend = BFF du contrat). Voir docs/sso.md.
 *
 * Publics : /sso/config, /sso/start, /sso/exchange. Avec Bearer : /sso/logout, /contexts,
 * /switch-context (exigé par SecurityConfig).
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/auth")
@Tag(name = OpenApiConfig.TAG_AUTH)
public class SsoAuthController {

    private final SsoService ssoService;
    private final SsoProperties properties;
    private final boolean passwordLoginEnabled;

    public SsoAuthController(
            SsoService ssoService,
            SsoProperties properties,
            @Value("${application.auth.password-login-enabled:true}") boolean passwordLoginEnabled) {
        this.ssoService = ssoService;
        this.properties = properties;
        this.passwordLoginEnabled = passwordLoginEnabled;
    }

    /** Corps 200 de l'échange et du changement de contexte : celui de POST /login, plus le contexte. */
    public record SsoLoginData(
            String accessToken,
            String refreshToken,
            AuthPort.UserDetail user,
            String tenantId,
            String organizationId,
            String agencyId) {

        static SsoLoginData of(SsoService.SsoSession s) {
            return new SsoLoginData(s.auth().accessToken(), s.auth().refreshToken(), s.auth().user(),
                    s.tenantId(), s.organizationId(), s.agencyId());
        }
    }

    public record ExchangeRequest(String code, String state) {}
    public record LogoutRequest(String refreshToken) {}
    public record SwitchContextRequest(UUID tenantId, UUID organizationId, UUID agencyId) {}

    @GetMapping("/sso/config")
    @Operation(summary = "Modes de connexion disponibles (SSO, mot de passe)")
    public Map<String, Object> config() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ssoEnabled", ssoService.isConfigured());
        body.put("passwordLoginEnabled", passwordLoginEnabled);
        body.put("portalUrl", ssoService.portalUrl());
        return body;
    }

    @GetMapping("/sso/start")
    @Operation(summary = "Départ SSO : redirection vers Yowyob One ID (state + PKCE)")
    public Mono<ResponseEntity<Void>> start(
            @RequestParam(name = "prompt", required = false) String prompt,
            @RequestParam(name = "organization_id", required = false) String organizationId,
            @RequestParam(name = "agency_id", required = false) String agencyId) {
        return ssoService.start(prompt, organizationId, agencyId)
                .map(result -> {
                    ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.FOUND)
                            .location(URI.create(result.redirectUrl()))
                            .cacheControl(CacheControl.noStore());
                    if (result.state() != null) {
                        builder.header(HttpHeaders.SET_COOKIE, pendingCookie(result.state(), properties.getPendingTtl()).toString());
                    }
                    return builder.<Void>build();
                })
                .onErrorResume(e -> {
                    log.error("❌ [SSO] Départ impossible : {}", e.getMessage());
                    return Mono.just(ResponseEntity.status(HttpStatus.FOUND)
                            .location(URI.create(properties.frontUrlOrDefault() + "/login?erreur=sso-indisponible"))
                            .cacheControl(CacheControl.noStore())
                            .build());
                });
    }

    @PostMapping("/sso/exchange")
    @Operation(summary = "Retour SSO : échange du code, ouvre la session FleetMan (même corps que /login)")
    public Mono<ResponseEntity<Object>> exchange(@RequestBody(required = false) ExchangeRequest request,
                                                 ServerWebExchange exchange) {
        HttpCookie cookie = exchange.getRequest().getCookies().getFirst(properties.getCookieName());
        String cookieState = cookie != null ? cookie.getValue() : null;
        String code = request != null ? request.code() : null;
        String state = request != null ? request.state() : null;
        String clearCookie = pendingCookie("", Duration.ZERO).toString();

        return ssoService.exchange(code, state, cookieState)
                .map(session -> ResponseEntity.ok()
                        .cacheControl(CacheControl.noStore())
                        .header(HttpHeaders.SET_COOKIE, clearCookie)
                        .<Object>body(ApiResponse.ok(SsoLoginData.of(session))))
                .onErrorResume(e -> {
                    HttpStatus status;
                    String error;
                    String message;
                    if (e instanceof DomainException domain) {
                        status = domain.getStatus();
                        error = domain.getBusinessCode();
                        message = domain.getMessage();
                    } else {
                        log.error("❌ [SSO] Échange en échec : {}", e.toString());
                        status = HttpStatus.BAD_REQUEST;
                        error = SsoException.SSO_ERROR;
                        message = "La connexion n'a pas pu être finalisée : recommencez.";
                    }
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("error", error);
                    body.put("message", message);
                    return Mono.just(ResponseEntity.status(status)
                            .cacheControl(CacheControl.noStore())
                            .header(HttpHeaders.SET_COOKIE, clearCookie)
                            .<Object>body(body));
                });
    }

    @PostMapping("/sso/logout")
    @Operation(summary = "Déconnexion SSO : révocation au noyau et adresse de déconnexion du portail")
    public Mono<Map<String, String>> logout(
            @RequestHeader(HttpHeaders.AUTHORIZATION) String authorization,
            @RequestBody(required = false) LogoutRequest request) {
        return ssoService.logout(bearer(authorization), request != null ? request.refreshToken() : null)
                .map(url -> Map.of("logoutUrl", url));
    }

    @GetMapping("/contexts")
    @Operation(summary = "Organisations et agences de l'utilisateur (relais de GET /api/auth/me/contexts)")
    public Mono<ResponseEntity<Object>> contexts(@RequestHeader(HttpHeaders.AUTHORIZATION) String authorization) {
        return ssoService.contexts(bearer(authorization))
                .map(data -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).<Object>body(data))
                .onErrorResume(SsoException.class, e -> Mono.just(contextError(e)));
    }

    @PostMapping("/switch-context")
    @Operation(summary = "Changer d'organisation ou d'agence sans mot de passe (nouveaux jetons)")
    public Mono<ResponseEntity<Object>> switchContext(
            @RequestHeader(HttpHeaders.AUTHORIZATION) String authorization,
            @RequestBody SwitchContextRequest request) {
        return ssoService.switchContext(bearer(authorization), request.tenantId(), request.organizationId(), request.agencyId())
                .map(outcome -> {
                    if (outcome.mfaRequired()) {
                        Map<String, Object> body = new LinkedHashMap<>();
                        body.put("mfaRequired", true);
                        body.put("ssoUrl", outcome.ssoUrl());
                        return ResponseEntity.status(HttpStatus.ACCEPTED).<Object>body(body);
                    }
                    return ResponseEntity.ok()
                            .cacheControl(CacheControl.noStore())
                            .<Object>body(ApiResponse.ok(SsoLoginData.of(outcome.session())));
                })
                .onErrorResume(SsoException.class, e -> Mono.just(contextError(e)));
    }

    // ── Outils ──────────────────────────────────────────────────────────────

    private ResponseCookie pendingCookie(String value, Duration maxAge) {
        return ResponseCookie.from(properties.getCookieName(), value)
                .httpOnly(true)
                .secure(properties.isCookieSecureEffective())
                // Lax est nécessaire : le retour du portail est une navigation venant d'un autre site.
                .sameSite("Lax")
                .path("/")
                .maxAge(maxAge)
                .build();
    }

    private static ResponseEntity<Object> contextError(SsoException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("errorCode", e.getBusinessCode());
        body.put("message", e.getMessage());
        return ResponseEntity.status(e.getStatus()).body(body);
    }

    private static String bearer(String authorization) {
        if (authorization == null) return null;
        String value = authorization.trim();
        return value.regionMatches(true, 0, "Bearer ", 0, 7) ? value.substring(7).trim() : value;
    }
}
