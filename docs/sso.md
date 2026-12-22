# Connexion Yowyob One ID (SSO) côté backend

Le backend Spring est le **BFF** (serveur intermédiaire) du contrat SSO Yowyob : il détient
l'identifiant et la clé de notre application cliente du noyau, fabrique le state et le
vérificateur PKCE, et échange le code. Le navigateur ne voit jamais la clé ni le vérificateur.

Références : `SSO & PAYMENT/SSO-CONTRAT.md`, guide public `https://auth-dev.yowyob.com/docs/sso`,
plan `docs/integration/plan-sso-paiement-yowyob.md` (racine du dépôt).

## 1. Configuration

| Propriété | Variable | Défaut (dev) | Rôle |
|---|---|---|---|
| `application.sso.enabled` | `SSO_ENABLED` | `true` | Interrupteur général |
| `application.sso.portal-url` | `YOWAUTH_URL` | `https://auth-dev.yowyob.com` | Portail Yowyob One ID |
| `application.sso.redirect-uri` | `YOWAUTH_REDIRECT_URI` | `http://localhost:3100/auth/callback` | Adresse de retour déclarée, à l'identique |
| `application.sso.kernel-base-url` | `KERNEL_SSO_BASE_URL` | `https://kernel-core-dev.yowyob.com` | Racine du noyau (`/oauth2/token`) |
| `application.sso.front-url` | `FRONT_BASE_URL` | `http://localhost:3100` | Retours d'erreur et retour après déconnexion |
| `application.sso.pending-ttl` | | `10m` | Durée d'une connexion en cours (Redis et cookie) |
| `application.sso.cookie-name` | | `fleetman-sso` | Cookie qui lie le navigateur au parcours |
| `application.sso.cookie-secure` | `SSO_COOKIE_SECURE` | vide = automatique | `Secure` si `redirect-uri` est en https |
| `application.auth.password-login-enabled` | `AUTH_PASSWORD_LOGIN_ENABLED` | `true` | Ancienne connexion par mot de passe |

Le client SSO est **le même** que pour les appels au noyau : `KERNEL_CLIENT_ID` (client_id) et
`KERNEL_API_KEY` (client_secret). Aucun secret n'est dans les fichiers suivis.

Le SSO est considéré **disponible** si `enabled` est vrai et que portail, adresse de retour,
racine du noyau, client id et clé sont renseignés (`GET /api/v1/auth/sso/config`).

### Bases d'URL du noyau (hypothèse à confirmer)

- `POST /oauth2/token` : **racine** du noyau (`KERNEL_SSO_BASE_URL`), comme le publie
  `/.well-known/openid-configuration` (`token_endpoint = https://kernel-core-dev.yowyob.com/oauth2/token`).
- `POST /api/auth/logout`, `GET /api/auth/me/contexts`, `POST /api/auth/switch-context` : même base
  que nos autres clients d'authentification Kernel, `KERNEL_URL` (`…/kernel-api`), où sont déjà
  servis `/api/auth/refresh` et `/api/auth/select-context`. Le SDK Yowyob les appelle à la racine :
  si `/kernel-api/api/auth/me/contexts` répond 404 en vrai, il faudra pointer ces trois routes sur la
  racine (changer la base `apiClient` dans `SsoConfig`).
- Ces appels envoient `Authorization` (jeton de l'utilisateur), `X-Client-Id` et `X-Api-Key`, **sans**
  `X-Tenant-Id` : le contexte est celui du jeton.

## 2. Points d'entrée

| Méthode et chemin | Accès | Réponse |
|---|---|---|
| `GET /api/v1/auth/sso/config` | public | `{ssoEnabled, passwordLoginEnabled, portalUrl}` |
| `GET /api/v1/auth/sso/start?prompt=&organization_id=&agency_id=` | public | 302 vers `{portail}/authorize?…` et cookie `fleetman-sso` |
| `POST /api/v1/auth/sso/exchange` `{code, state}` | public, cookie requis | 200 corps de `/login` + contexte, ou 400/503 `{error, message}` |
| `POST /api/v1/auth/sso/logout` `{refreshToken?}` | Bearer | 200 `{logoutUrl}` |
| `GET /api/v1/auth/contexts` | Bearer | relais de `data` du noyau : `{application, current, contexts[]}` |
| `POST /api/v1/auth/switch-context` `{tenantId, organizationId, agencyId}` | Bearer | 200, 202, 403 ou 404 (ci-dessous) |

### Départ (`/sso/start`)

- `prompt` : seules les valeurs `login`, `create`, `select_account` sont transmises ; les autres
  sont ignorées.
- `organization_id`, `agency_id` : transmis seulement si ce sont des UUID canoniques.
- PKCE : vérificateur = 32 octets aléatoires en base64url (43 caractères), défi =
  base64url(SHA-256(vérificateur)), méthode `S256`. State = 24 octets aléatoires en base64url.
- Redis : `fleetman:sso:pending:<sha256(state)>` → vérificateur, expiration 10 min.
- Cookie : `fleetman-sso=<state>; HttpOnly; SameSite=Lax; Path=/; Max-Age=600` (+ `Secure` en https).
  `Lax` est nécessaire : le retour du portail est une navigation venant d'un autre site.
- SSO non disponible : 302 vers `{front-url}/login?erreur=sso-indisponible`, sans cookie.

### Échange (`/sso/exchange`)

1. Cookie absent : `400 login_expired`.
2. L'entrée Redis du state du cookie est **lue et supprimée** (GETDEL) avant toute vérification :
   usage unique, y compris en cas d'erreur. Absente ou expirée : `400 login_expired`.
3. `state` du corps différent du cookie (comparaison en temps constant) ou `code` vide :
   `400 invalid_state`.
4. `POST {racine}/oauth2/token` en `application/x-www-form-urlencoded`, `client_secret_post` :
   `grant_type=authorization_code`, `client_id`, `client_secret`, `code`, `redirect_uri`, `code_verifier`.
   - `invalid_grant` (code expiré, déjà utilisé, mauvais PKCE…) : `400 invalid_grant` ;
   - `invalid_client` (clé fausse) et autres refus : `400 sso_error` (journal : vérifier `KERNEL_API_KEY`) ;
   - noyau injoignable ou SSO non configuré : `503 sso_error`.
5. La session FleetMan est ouverte par **le même chemin que la connexion par mot de passe**
   (`AuthService.openSession` : rattachement au compte local, profil de rôle, compte suspendu ou
   supprimé refusé, entreprise, chauffeur). Le profil vient du JWT (signature vérifiée par JWKS)
   complété par `GET /api/users/me` (identifiant, email, téléphone), au mieux. Un compte bloqué
   donne `403 {error: "AUTH_002", message}`.
6. Le cookie est effacé dans tous les cas (`Max-Age=0`), réponse `Cache-Control: no-store`.

Corps 200 (celui de `POST /api/v1/auth/login`, plus le contexte dans `data`) :

```json
{ "success": true, "message": null, "timestamp": "…",
  "data": { "accessToken": "…", "refreshToken": "…", "user": { … },
            "tenantId": "…", "organizationId": "…", "agencyId": null } }
```

`agencyId: null` = session sur toute l'organisation. Les valeurs viennent de la réponse du noyau
(`tenant_id`, `organization_id`, `agency_id`), à défaut des claims du JWT.

### Déconnexion (`/sso/logout`)

Révoque au noyau (`POST /api/auth/logout`, Bearer + `refreshToken`) au mieux : une erreur du noyau
n'empêche pas la déconnexion. Rend `{logoutUrl: "{portail}/logout?post_logout_redirect_uri={front}/login"}`,
où le front envoie le navigateur après avoir effacé sa session.

### Changement de contexte (`/switch-context`)

| Réponse du noyau | Réponse FleetMan |
|---|---|
| 200 avec session | 200, même corps que l'échange (nouveaux jetons) |
| 200 avec `nextStep: CONFIRM_MFA` | 202 `{mfaRequired: true, ssoUrl: "/api/v1/auth/sso/start?prompt=select_account&organization_id=…&agency_id=…"}` (chemin relatif au backend) |
| 403 | 403 `{errorCode: CONTEXT_NOT_AVAILABLE \| AGENCY_NOT_AVAILABLE, message}` (motif du noyau) |
| 404 (noyau sans cette route) | 404 `{errorCode: SWITCH_UNSUPPORTED, message}` |
| 401 | 401 `AUTH_005` (session expirée) |

`GET /contexts` utilise les mêmes codes d'erreur.

### Agence dans le jeton

`AuthPrincipal.agencyId(auth)` (claims `agencyId` ou `aid`), ainsi que `organizationId(auth)`
(`organizationId`/`oid`) et `tenantId(auth)` (`tenantId`/`tid`), lus sur le jeton déjà vérifié.

### Ancienne connexion par mot de passe

`application.auth.password-login-enabled=false` : `/login`, `/register`, `/forgot-password`,
`/reset-password`, `/discover-contexts` et `/select-context` répondent **404**
(`PasswordLoginGateWebFilter`). `/refresh` et `/me` restent ouverts. Vrai en dev et pour les
scripts de test, faux en production.

## 3. Parcours

```
Navigateur (front :3100)          Backend FleetMan (:8081)              Yowyob One ID / noyau
  <a href=".../sso/start">  ──>  state + PKCE → Redis (10 min)
                            <──  302 portail/authorize + cookie fleetman-sso
  ... connexion, MFA, choix de l'organisation / de l'agence sur le portail ...
  /auth/callback?code&state (page du front)
  fetch POST /sso/exchange  ──>  GETDEL Redis, vérifie state = cookie
   (credentials: include)        POST {racine}/oauth2/token  ─────────────────>
                                 profil FleetMan (compte local, rôles)  <──────
                            <──  corps de /login + tenantId, organizationId, agencyId
```

## 4. CORS et sécurité

- `/api/v1/auth/**` est public, sauf `/sso/logout`, `/contexts` et `/switch-context` (jeton exigé
  par `SecurityConfig`).
- CORS : `allowedOriginPatterns("*")` et `allowCredentials(true)` étaient déjà en place : le front
  peut appeler `/sso/exchange` avec `credentials: "include"`. Le cookie posé par `localhost:8081`
  est envoyé à `localhost:8081` depuis `localhost:3100` (même site). En production, front et API
  doivent rester sous le même site (`*.yowyob.com`) pour que le cookie `SameSite=Lax` parte.
- Aucun jeton, code, vérificateur ni clé n'est journalisé.

## 5. À déclarer sur la plateforme (administrateur Yowyob)

Envoyer notre `clientId` (`KERNEL_CLIENT_ID`) et les adresses de retour, une par environnement :

```http
PUT https://kernel-core-dev.yowyob.com/api/client-applications/{clientApplicationId}/redirect-uris
{ "redirectUris": [
    "http://localhost:3100/auth/callback",
    "https://fleetman-dev.yowyob.com/auth/callback"
] }
```

Comparaison exacte (ni préfixe, ni joker). Tant qu'elles ne sont pas déclarées, le portail affiche
« Cette application n'est pas correctement déclarée » et aucun essai réel n'est possible. Faire aussi
confirmer que le `client_secret` du SSO est bien notre App Key actuelle (`KERNEL_API_KEY`).

## 6. Code

| Couche | Fichier |
|---|---|
| Ports | `domain/ports/out/SsoKernelPort`, `domain/ports/out/SsoPendingStorePort` |
| Erreurs | `domain/exception/SsoException` |
| Service | `application/service/SsoService`, `AuthService.loginWithKernelTokens` / `openSession` |
| Noyau | `infrastructure/adapters/outbound/external/KernelSsoAdapter`, `KernelAuthAdapter.getSessionUser` |
| Redis | `infrastructure/adapters/outbound/persistence/RedisSsoPendingStore` |
| REST | `infrastructure/adapters/inbound/rest/SsoAuthController` |
| Config | `infrastructure/config/SsoProperties`, `SsoConfig`, `security/PasswordLoginGateWebFilter`, `security/JwtClaims` |
| Tests | `SsoServiceTest`, `SsoAuthControllerTest`, `KernelSsoAdapterTest`, `RedisSsoPendingStoreTest`, `PasswordLoginGateWebFilterTest` |
