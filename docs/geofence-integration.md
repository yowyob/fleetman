# Intégration de l'API Geofence

FleetMan délègue la surveillance des positions à l'API Geofence (plateforme du projet G4). Le gestionnaire dessine des zones par flotte ; pendant un trajet, chaque position GPS du chauffeur est transmise à Geofence, qui évalue les règles et renvoie des alertes. FleetMan les rattache au véhicule, au trajet et à la zone, puis prévient le gestionnaire.

Cette première version n'utilise que les fonctions de Geofence qui marchent au 11/12/2026 (voir `docs/geofence/rapport-retest-2026-12-11.md` à la racine du dépôt de travail).

## Fonctionnement

| Étape | Ce que fait FleetMan |
|---|---|
| Zones | Le gestionnaire crée des cercles (50 m à 50 km) ou des polygones (3 à 100 sommets) sur la page *Géofencing*. Chaque zone déclenche une alerte à la sortie (`EXIT`, le véhicule doit rester dedans) ou à l'entrée (`ENTRY`, zone interdite). Une zone peut être suspendue sans être supprimée. |
| Inscription | Au premier point GPS d'un trajet, le véhicule est inscrit chez Geofence : un objet créé à partir du template « Véhicule », identifié par `<préfixe>-<id du véhicule>`. La clé de dispositif `dev_` reçue est chiffrée (AES-GCM, `GEOFENCE_DEVICE_KEY_SECRET`) dans `fleet.geofence_vehicle_links`. |
| Zones du véhicule | Les zones actives de la flotte sont appliquées au paramètre GPS de l'objet. Toute modification de zone marque les véhicules de la flotte « à resynchroniser » ; la mise à jour part avec la position suivante. |
| Positions | Chaque point GPS reçu par `TripTrackingService` est envoyé en lot (position et vitesse). Un échec Geofence ne bloque jamais le suivi du trajet : l'erreur est gardée dans `last_error`. |
| Alertes | Lues toutes les 30 s (mode `poll`) ou reçues par webhook signé (mode `webhook`), puis enregistrées dans `fleet.geofence_alerts` avec un message en français. Une alerte reçue par les deux canaux n'est gardée qu'une fois ; une répétition (même véhicule, même type, même zone dans les 15 minutes) est conservée sans notification. |
| Vitesse | Le template applique un seuil de vitesse (`GEOFENCE_SPEED_LIMIT_KMH`, 90 km/h par défaut). |

## Configuration

Toutes les valeurs viennent du fichier `.env` (voir `.env.example`). Sans clé plateforme, FleetMan démarre normalement et la page affiche que le service n'est pas activé : les zones sont enregistrées, mais rien n'est surveillé.

| Variable | Rôle |
|---|---|
| `GEOFENCE_URL` | Adresse de l'API (`http://13.49.68.169/v1`) |
| `GEOFENCE_PLATFORM_API_KEY` | Clé `gf_org_…` créée dans l'espace plateforme Geofence, menu *Clés API* |
| `GEOFENCE_DEVICE_KEY_SECRET` | Secret de chiffrement des clés `dev_` (`openssl rand -hex 32`). Obligatoire si la clé plateforme est renseignée. Le changer rend illisibles les clés déjà stockées : il faut alors vider `fleet.geofence_vehicle_links`. |
| `GEOFENCE_INSTANCE_PREFIX` | Un préfixe par environnement partageant le même compte Geofence (`fleetman-dev`, `fleetman-prod`…) |
| `GEOFENCE_SPEED_LIMIT_KMH` | Seuil d'alerte de vitesse |
| `GEOFENCE_ALERT_MODE` | `poll`, `webhook` ou `both` |
| `GEOFENCE_POLL_DELAY_MS` | Intervalle de lecture des alertes en mode `poll` (30 000 par défaut) |
| `GEOFENCE_WEBHOOK_PUBLIC_URL` | Mode webhook : URL publique du backend, sans le chemin |
| `GEOFENCE_WEBHOOK_SECRET` | Mode webhook : secret de signature HMAC-SHA256 (`openssl rand -hex 32`) |

### Choisir le mode des alertes

- **`poll`** (par défaut) : aucune URL publique nécessaire, adapté au poste de développement. Les alertes arrivent avec 30 s de retard au plus.
- **`webhook`** : au démarrage, FleetMan enregistre `<GEOFENCE_WEBHOOK_PUBLIC_URL>/api/v1/public/webhooks/geofence` auprès de Geofence. Chaque appel est vérifié avec l'en-tête `X-Geofence-Signature` (`sha256=<hex>`) ; une signature absente ou fausse est refusée (401).
- **`both`** : webhook pour la réactivité, lecture périodique en filet de sécurité. Les doublons sont écartés.

## API FleetMan

Toutes les routes sont sous `/api/v1/geofence`, réservées au gestionnaire et à l'administrateur, limitées aux flottes visibles, et soumises à l'option d'abonnement `GEOFENCING`.

| Route | Rôle |
|---|---|
| `GET /status` | Service activé ou non, mode des alertes |
| `GET /zones?fleetId=` · `POST /zones` · `GET/PUT/DELETE /zones/{id}` | Zones d'une flotte |
| `PATCH /zones/{id}/active?value=` | Activer ou suspendre une zone |
| `GET /alerts?fleetId=&vehicleId=&unreadOnly=&limit=` | Alertes reçues |
| `PATCH /alerts/{id}/read` · `PATCH /alerts/read-all?fleetId=` | Marquer comme lues |
| `GET /vehicles/{vehicleId}/tracking` | État du suivi d'un véhicule (inscrit, zones à jour, dernière erreur) |

## Limites connues (Geofence au 11/12/2026)

| Défaut | Effet pour FleetMan | Contournement |
|---|---|---|
| **P13** : seul le premier cercle d'un objet est évalué | Plusieurs cercles par flotte ne seraient pas tous surveillés | Le premier cercle actif est envoyé tel quel, les suivants comme polygones de 32 côtés (`GeofenceZonePlan`). Quand Geofence sera corrigé, il suffira d'envoyer les cercles tels quels. |
| **P14** : après une alerte d'entrée, un passage direct dans une autre zone interdite n'est pas signalé | Un véhicule qui enchaîne deux zones interdites sans en ressortir ne donne qu'une alerte | Aucun côté FleetMan ; à faire corriger par Geofence |
| **P2** : 3 paramètres au plus par objet | Pas de carburant ni de statut moteur suivis par Geofence | Le template « Véhicule » se limite à la position et à la vitesse |
| **P10** : le compteur `alertesAujourdhui` reste à 0 | Aucun, FleetMan compte ses propres alertes | |
| **P12** : API en HTTP, sans TLS | Les clés `gf_org_` et `dev_` circulent en clair | **Bloquant pour la production** : n'activer qu'en développement et en démonstration |
| Messages d'alerte en anglais | | FleetMan recompose un message français à partir du type d'alerte et du nom de la zone |

## Remettre à zéro un environnement de test

La suppression d'un véhicule dans FleetMan ne supprime pas encore son objet Geofence (amélioration prévue). Pour repartir de zéro : supprimer les objets `<préfixe>-*` côté Geofence (`DELETE /objets/{id}` avec la clé plateforme), puis vider `fleet.geofence_vehicle_links`. Si seule la clé de chiffrement a changé, rien à faire : FleetMan supprime l'objet devenu inutilisable et réinscrit le véhicule au trajet suivant.
