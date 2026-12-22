# Yowyob One ID : entreprise = organisation, flotte = agence

> Vague SSO du 22/12/2026 (agent D, backend). Contrat partagé : `.agent-state/sso/CONTRACT.md`.
> Plan : `docs/integration/plan-sso-paiement-yowyob.md`, étape 3.

## 1. Correspondance des notions

| FleetMan | Kernel / Yowyob One ID | Où c'est stocké |
|---|---|---|
| Entreprise cliente (l'admin) | Organisation | `fleet.companies.kernel_organization_id` (unique) |
| Flotte | Agence de cette organisation | `fleet.fleets.kernel_agency_id` |
| Site (siège, dépôt, atelier) | rien | `fleet.company_sites`, local, jamais synchronisé |
| Gestionnaire | Fiche d'employé de l'organisation, dans l'agence d'une de ses flottes | `fleet.fleet_managers` + `fleet.manager_invitations` |
| Chauffeur | Fiche d'employé dans l'agence de sa flotte | `fleet.drivers` (+ `driver_registrations.kernel_user_id`) |

Avec le SSO, la personne crée son compte et son organisation sur Yowyob One ID. **FleetMan ne crée plus
ni organisation ni compte** : il crée seulement les agences (flottes) et rattache des personnes existantes.
Le mot « agence » n'apparaît pas dans les textes de l'interface (on dit « flotte »).

## 2. Migration 088 (`088-sso-company-organization.sql`)

- `companies.kernel_organization_id` + index unique partiel. Reprise : l'organisation la plus fréquente
  parmi les flottes de chaque entreprise ; si plusieurs entreprises pointent sur la même (cas de la démo,
  toutes les flottes sur `5e69f5c5-…`), elle va à celle qui y a le plus de flottes, à égalité à
  `admin@fleetman.cm`, puis à la plus ancienne. Si personne ne l'a reprise, l'organisation de démo va à
  l'entreprise de `admin@fleetman.cm`. **À vérifier par Joel** sur la base réelle.
- `fleets.kernel_agency_id`, `kernel_agency_sync_error`, `kernel_agency_synced_at`.
  `fleets.kernel_organization_id` est gardé : après 088 c'est l'organisation de l'entreprise qui contient
  l'agence, avant 088 l'ancienne organisation propre à la flotte (archive, aucune donnée supprimée).
- `fleet.platform_super_admins` : marqueur local du super-admin (seed : id `2c9a43d2-…` ou
  `superadmin@fleetman.cm`).
- `fleet.manager_invitations` : invitations de gestionnaires (une seule en attente par personne et entreprise).
- `driver_registrations.kernel_user_id` ; la contrainte de contact accepte une demande sans téléphone ni
  e-mail si elle vient d'un compte One ID.

Vérifiée sur une base PostgreSQL vide par `SsoCompanyMigrationIT` (lancé à la main, voir sa Javadoc).

## 3. Création d'une flotte = création d'une agence

`FleetAgencyProvisioner` (appelé par `FleetService.createFleet` / `createFleetAsAdmin`) :

1. organisation = `companies.kernel_organization_id` de l'entreprise de la flotte ;
2. `POST /api/organizations/{org}/agencies` avec **le jeton de l'appelant** (l'admin, propriétaire de son
   organisation) ; si le jeton manque ou si le Kernel le refuse, **le jeton du compte propriétaire** ;
3. succès : `kernel_agency_id`, `kernel_organization_id` et `kernel_agency_synced_at` posés.

**Échec Kernel : la flotte est quand même créée en local**, `kernel_agency_id` reste nul et le motif est
gardé dans `kernel_agency_sync_error` (la création n'échoue pas pour une panne du noyau). La reprise
`reconcile()` relie les flottes sans agence ; elle est **désactivée par défaut**
(`KERNEL_AGENCY_RECONCILE=true` pour l'activer, toutes les 15 min, 20 flottes par passage) car elle crée
de vraies agences sur le noyau avec le compte propriétaire, y compris pour les flottes de démo d'avant 088.

La suppression d'une flotte ferme son agence (`POST …/agencies/{id}/close`, meilleur effort).
La création d'organisation par flotte (`createOrganization`, `approve`, `services`) a été retirée : plus
aucun code ne l'appelait. Les véhicules d'une flotte sont créés dans son agence quand elle est connue
(`VehicleRemoteContext(org, agence)`), sinon dans la première agence de l'organisation comme avant.

Le JSON des flottes (`FleetResponse`) expose `kernelAgencyId` (nullable) pour le changement de contexte du front.

## 4. Rôles sans compte propriétaire (décision)

Le jeton One ID porte les permissions de l'organisation, pas forcément les rôles `FLEET_*` que le compte
propriétaire attribuait. **Le rôle FleetMan est donc tenu localement**, par les données qui font déjà foi
pour le périmètre (`LocalRoleService`) :

| Rôle | Règle locale |
|---|---|
| `FLEET_SUPER_ADMIN` | ligne dans `fleet.platform_super_admins` |
| `FLEET_ADMIN` | la personne est une entreprise (`companies.id`) et `users.approval_status = APPROVED` |
| `FLEET_MANAGER` | `fleet_managers.account_status = ACTIVE` |
| `FLEET_DRIVER` | fiche `fleet.drivers` non supprimée |

Les rôles du jeton, s'il en a, sont gardés (union). Une entreprise en attente de validation n'a **aucun**
rôle : elle ne voit que `/api/v1/onboarding/**`.

**Branchement à faire côté agent A** (fichiers qu'il possède) : appeler `LocalRoleService.enrich(user)`

- dans `JwtAuthenticationManager.resolveAndRebind`, après le rapprochement des id (sinon les
  `@PreAuthorize("hasRole('FLEET_ADMIN')")` refusent un admin One ID) ;
- dans `AuthService.openSession` et `refreshToken`, pour que la réponse de connexion / rafraîchissement
  porte le rôle local (le front lit le rôle dans cette réponse).

## 5. Accueil d'une personne One ID (`/api/v1/onboarding`, Bearer, aucun rôle exigé)

`GET /status` → `{state, organizationId, organizationName, role, reason, companyId}` :

| state | quand | reason |
|---|---|---|
| `READY` | rôle local ou dans le jeton | |
| `NEEDS_COMPANY` | organisation du jeton inconnue de FleetMan | |
| `PENDING_APPROVAL` | entreprise activée, pas encore validée par le super-admin | |
| `NO_ACCESS` | organisation connue mais aucun rôle | `NOT_INVITED` |
| `NO_ACCESS` | demande chauffeur One ID en attente | `DRIVER_REQUEST_PENDING` |
| `NO_ACCESS` | pas d'organisation dans la session | `NO_ORGANIZATION` |
| `NO_ACCESS` | inscription refusée | `REJECTED` |

`/status` accepte aussi une invitation de gestionnaire en attente pour la personne (par identité Yowyob,
e-mail ou identifiant) : elle devient `READY` / `FLEET_MANAGER`.

`POST /company` — corps : `{companyName, phone, requestedPlanId?, requestedBillingCycle?, documents:[{docType,
docNumber, fileUrl, fileMimeType, fileOriginalName, issuer, issueDate?, expiryDate?, notes?}], firstName?,
lastName?, legalForm?, registrationNumber?, taxId?, sector?, address?, city?, country?}`. Crée le compte
local (id = identité Yowyob, `approval_status = PENDING`, compte actif pour que le jeton reste accepté),
l'entreprise liée à l'organisation du jeton, sur le plan demandé ou le premier plan gratuit (Découverte),
et ses pièces (CNI + casier obligatoires, comme l'inscription publique). Elle apparaît dans la liste des
demandes du super-admin, qui l'approuve exactement comme avant. Erreurs : `ONB_001` pas d'organisation,
`ONB_002` organisation déjà activée (409), `ONB_003` déjà un accès (409), `ONB_004` données invalides.

Les pièces sont envoyées avant par `POST /api/v1/files/upload?category=subscription` : cette catégorie est
déjà ouverte sans rôle (inscription publique), avec ou sans Bearer.

## 6. Invitation d'un gestionnaire

`POST /api/v1/admin/management/manager-invitations` (admin) `{identifier, firstName?, lastName?, phone?, fleetIds[]}`,
`GET` (liste), `DELETE /{id}` (annuler une invitation en attente).

Route Kernel retenue (swagger `Kernel/swagger version 2.json`) : **`POST /api/employees/invite?organizationId={org}`**
`{email, firstName, lastName, phoneNumber, agencyId, jobTitle}` → fiche d'employé (`userId`, `agencyId`).
C'est la « fiche d'employé » que le cahier SSO cite pour limiter une personne à ses agences. Autres routes
vues et écartées : `POST /api/organizations/{id}/actors` (lien d'acteur sans agence),
`POST /api/agencies/{id}/affiliations` (affiliation de clients), `POST /api/roles/assignments`
(rôle par portée, demande l'id du rôle).

- Appel avec le jeton de l'admin, repli sur le compte propriétaire ; l'agence est celle de la **première**
  flotte (une fiche d'employé n'a qu'une agence) ; le périmètre réel reste local (`fleets.manager_id`).
- Identité Yowyob connue (réponse Kernel, ou identifiant saisi sous forme d'UUID) : le profil gestionnaire
  est créé tout de suite et les flottes lui sont transférées (`assignFleetsToManager`, mêmes contrôles
  qu'un transfert) → `ACCEPTED`. Sinon `PENDING` jusqu'à la première connexion de la personne.
- Échec Kernel : invitation gardée en local avec `kernel_sync_error`.
- Refus : personne déjà admin d'une entreprise ou chauffeur (`ONB_007`).

## 7. Inscription des chauffeurs

Avant : demande avec le code de flotte → le gestionnaire accepte → code d'activation de 8 caractères →
le chauffeur crée son compte (Kernel) et son mot de passe.

Avec One ID :

1. le chauffeur crée son compte sur Yowyob One ID, se connecte, puis
   `POST /api/v1/onboarding/driver-request {fleetCode, firstName, lastName, licenceNumber, phone?}` ;
   la demande garde son identité Yowyob (`kernel_user_id`) ;
2. le gestionnaire accepte (`POST /api/v1/driver-registrations/{id}/approve`, inchangé) : **le compte
   existant est rattaché** tout de suite (compte local, fiche chauffeur, statut `ACTIVATED`, fiche d'employé
   Kernel dans l'agence de la flotte si un e-mail est connu, notification au chauffeur). Pas de code, pas de
   création de compte ; le chauffeur complète ensuite son profil comme avant.

Compatibilité : une demande sans `kernel_user_id` (route publique, données de démo, application mobile
encore sans SSO) suit l'ancien circuit avec code d'activation, inchangé.

## 8. Points ouverts

- Branchement de `LocalRoleService.enrich` par l'agent A (section 4) : sans lui, un admin One ID approuvé
  n'a pas encore ses droits dans les autres routes, et `/auth/refresh` ne renvoie pas son rôle.
- Le jeton d'un admin d'entreprise peut-il créer des agences et des fiches d'employé ? Non testé en
  direct (étape 0.7 du plan). Le repli sur le compte propriétaire couvre le refus.
- Propriétaire de l'organisation de démo `5e69f5c5-…` dans la base réelle (section 2).
- `ORGANIZATION_SUSPENDED` (Kernel) désactive maintenant les gestionnaires de toutes les flottes de
  l'organisation, puisqu'elle est l'entreprise.
