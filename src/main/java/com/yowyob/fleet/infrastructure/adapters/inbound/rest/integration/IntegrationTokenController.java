package com.yowyob.fleet.infrastructure.adapters.inbound.rest.integration;

import com.yowyob.fleet.application.service.integration.IntegrationClientService;
import com.yowyob.fleet.domain.model.IntegrationScope;
import com.yowyob.fleet.infrastructure.config.security.integration.IntegrationSecurityConfig;
import com.yowyob.fleet.infrastructure.config.security.integration.IntegrationTokenService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Émission des jetons d'application (OAuth 2.0, RFC 6749 § 4.4 « client credentials »).
 * Identifiants dans le corps (client_id, client_secret) ou en HTTP Basic.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Integration API: token")
public class IntegrationTokenController {

    private final IntegrationClientService clients;
    private final IntegrationTokenService tokens;

    @PostMapping(value = IntegrationSecurityConfig.TOKEN_PATH, consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Obtenir un jeton d'application (grant_type=client_credentials)", security = {},
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @io.swagger.v3.oas.annotations.media.Content(
                    mediaType = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = TokenForm.class))))
    public Mono<ResponseEntity<Map<String, Object>>> token(ServerWebExchange exchange) {
        return exchange.getFormData().flatMap(form -> {
            if (!"client_credentials".equals(form.getFirst("grant_type"))) {
                return Mono.just(error(HttpStatus.BAD_REQUEST, "unsupported_grant_type",
                        "Seul grant_type=client_credentials est accepté."));
            }
            String[] basic = basic(exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            String clientId = basic != null ? basic[0] : form.getFirst("client_id");
            String secret = basic != null ? basic[1] : form.getFirst("client_secret");
            return clients.authenticate(clientId, secret)
                    .map(client -> issue(client, form))
                    .defaultIfEmpty(error(HttpStatus.UNAUTHORIZED, "invalid_client",
                            "Identifiant ou secret d'application invalide, ou application révoquée."));
        });
    }

    /** Champs du formulaire, pour la documentation Swagger. */
    @io.swagger.v3.oas.annotations.media.Schema(name = "IntegrationTokenForm")
    public record TokenForm(
            @io.swagger.v3.oas.annotations.media.Schema(example = "client_credentials", requiredMode = io.swagger.v3.oas.annotations.media.Schema.RequiredMode.REQUIRED) String grant_type,
            @io.swagger.v3.oas.annotations.media.Schema(example = "fmc_...") String client_id,
            @io.swagger.v3.oas.annotations.media.Schema(example = "fms_...") String client_secret,
            @io.swagger.v3.oas.annotations.media.Schema(description = "Droits demandés, séparés par des espaces (tous si vide)", example = "fleet.read availability.read") String scope) {}

    private ResponseEntity<Map<String, Object>> issue(IntegrationClientService.AuthenticatedClient client,
                                                      MultiValueMap<String, String> form) {
        Set<String> scopes = new LinkedHashSet<>(client.scopes());
        String requested = form.getFirst("scope");
        if (requested != null && !requested.isBlank()) {
            Set<String> asked = new LinkedHashSet<>();
            for (String s : requested.trim().split("\\s+")) {
                if (IntegrationScope.of(s).isEmpty() || !client.scopes().contains(s)) {
                    return error(HttpStatus.BAD_REQUEST, "invalid_scope",
                            "Droit non accordé à cette application : " + s + ".");
                }
                asked.add(s);
            }
            scopes = asked;
        }
        IntegrationTokenService.IssuedToken token = tokens.issue(client.id(), client.clientId(), scopes);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", token.value());
        body.put("token_type", "Bearer");
        body.put("expires_in", token.expiresIn());
        body.put("scope", String.join(" ", token.scopes()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Pragma", "no-cache").body(body);
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String code, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("error_description", description);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).cacheControl(CacheControl.noStore());
        if (status == HttpStatus.UNAUTHORIZED) {
            builder.header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"fleetman-integration\"");
        }
        return builder.body(body);
    }

    /** Identifiant et secret d'un en-tête HTTP Basic ; null s'il n'y en a pas. */
    static String[] basic(String header) {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) return null;
        try {
            String decoded = new String(Base64.getDecoder().decode(header.substring(6).trim()), StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            if (colon <= 0) return null;
            String id = java.net.URLDecoder.decode(decoded.substring(0, colon), StandardCharsets.UTF_8);
            String secret = java.net.URLDecoder.decode(decoded.substring(colon + 1), StandardCharsets.UTF_8);
            return new String[]{id, secret};
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
