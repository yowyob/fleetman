# FleetMan API contracts

FleetMan manages vehicles, drivers, their availability and the missions they carry out. These contracts
open those services to any application that needs them: a logistics platform, a marketplace, a tracking
system, an analytics or planning tool.

| File | Format | What it describes |
|---|---|---|
| [`fleetman-integration-api.v1.yaml`](fleetman-integration-api.v1.yaml) | OpenAPI 3.1 | REST API: read capacity, request a mission, follow it, report incidents, read KPIs |
| [`fleetman-events.v1.asyncapi.yaml`](fleetman-events.v1.asyncapi.yaml) | AsyncAPI 3.0 | Kafka events FleetMan publishes (and those it consumes) |
| [`fleetman-integration-api.v1.html`](fleetman-integration-api.v1.html) | HTML | Readable version of the REST contract (open it in a browser) |

Status: **version 1, draft**. Every operation and event says whether it can be used today
(`available` / `published`) or has to be built (`planned`). Nothing in a `planned` item is available yet.

## 1. What you can do

| You want to... | REST operations | Events to listen to |
|---|---|---|
| Find a free vehicle and driver for a job | `GET /availability` | `fleet.vehicle.status-changed` |
| Have FleetMan carry out a delivery or a transport | `POST /assignment-requests`, `GET /assignment-requests/{id}` | `fleet.assignment-request.decided` |
| Follow a mission and its stops | `GET /missions/{id}`, `GET /missions/{id}/positions` | `fleet.mission.status-changed`, `fleet.mission.stop-updated` |
| Match FleetMan missions with your own data | `PUT /missions/{id}/references` | references are echoed in mission events |
| Report an incident your system detected | `POST /incidents` | `fleet.incident.reported` |
| Analyse activity, plan, predict | `GET /missions`, `GET /kpis/fleets/{id}` | `fleet.incident.reported`, `fleet.maintenance.created` |
| Propose a better vehicle or driver for a mission | `POST /reassignment-suggestions` | `fleet.mission.status-changed` |
| Know which fleets, vehicles and drivers you may use | `GET /fleets`, `GET /vehicles`, `GET /drivers` | |

## 2. Getting access

1. Ask the FleetMan team for a client application, naming the operations you need.
2. The FleetMan super administrator registers it and gives you a **client id** (`fmc_...`) and a
   **secret** (`fms_...`) with the matching **scopes** (`availability.read`, `mission.read`, ...).
   The secret is shown only once: keep it in a secret store, never in your code or in a browser.
3. Each company using FleetMan decides which client applications may use its fleets (its administrator
   authorises or withdraws your application in FleetMan). You only ever see the fleets of the companies
   that authorised you; a withdrawal or a revocation takes effect at once.

## 3. Calling the API

Base URL: `https://traefikdev.yowyob.com/fleet-management/api/integration/v1` (always through the API gateway).

Get a token (OAuth 2.0 client credentials, valid one hour), then send it on every call. Ask for a new
token when it expires:

```bash
BASE=https://traefikdev.yowyob.com/fleet-management/api/integration/v1
TOKEN=$(curl -s -X POST $BASE/oauth/token \
  -d grant_type=client_credentials -d client_id=$CLIENT_ID -d client_secret=$CLIENT_SECRET \
  -d scope="availability.read mission.read" | jq -r .access_token)

curl -H "Authorization: Bearer $TOKEN" \
  "$BASE/availability?from=2026-11-25T08:00:00%2B01:00&to=2026-11-25T12:00:00%2B01:00&fleetId=$FLEET"
```

### Rules every client must follow

| Rule | Why |
|---|---|
| Send an `Idempotency-Key` (a new UUID per action) on every `POST`/`PUT`, and reuse the same key when you retry | A retry after a timeout or a lost answer returns the stored answer instead of doing the action twice |
| Send `X-Correlation-Id` with your own flow id | FleetMan echoes it in the answer, and in the events of a mission created from your assignment request |
| Branch on the error `code`, never on the `detail` text | Codes are stable; texts are in French and may change |
| Ignore unknown fields | FleetMan may add fields within version 1 |
| On `429`, wait `Retry-After` seconds | Rate limit per client application, or the same key still being processed |
| Times: ISO-8601 with offset for slots, UTC for instants | `2026-11-25T08:00:00+01:00`, `2026-11-25T07:00:00Z` |

### Your own references

Any mission (and any stop) can carry identifiers from your system, as `{ "system", "type", "id" }`:

```json
{ "references": [
  { "system": "my-logistics-app", "type": "order",  "id": "ORD-2026-000184" },
  { "system": "my-logistics-app", "type": "parcel", "id": "PKG-88412" }
] }
```

They are returned with the mission and echoed in its events, so you never have to keep your own mapping.

### Errors

Errors use RFC 9457 Problem Details with a FleetMan `code`:

```json
{ "type": "about:blank", "title": "Conflict", "status": 409, "code": "TRP_013",
  "detail": "Ce véhicule est déjà engagé (trajet ou affectation à un autre conducteur) sur ce créneau horaire." }
```

| Status | Meaning | Examples of `code` |
|---|---|---|
| 400 | Invalid input (`detail` names the invalid field) | `INT_006` slot, `INT_007` Idempotency-Key, `INT_011`, `INT_102`, `INT_301`, `INT_302`, `INT_401`..`INT_405` |
| 401 | Missing, invalid or expired token; client revoked | `INT_001` token, `INT_002` client revoked |
| 403 | Scope missing or resource outside the authorised companies | `INT_003` scope, `INT_004` company |
| 404 | Unknown | `INT_005`, `INT_407` |
| 409 | State does not allow it (slot taken, mission already departed) | `TRP_013` vehicle busy, `TRP_014` driver busy, `INT_101` externalRef used, `INT_107` request closed, `INT_108` mission departed, `INT_303` mission closed |
| 422 | A FleetMan rule refuses it | `DRV_011` licence category, `DRV_026` other fleet, `TRP_027` stops, `INT_103`..`INT_106`, `INT_406` |
| 429 | Too many requests | |

## 4. Example: having a delivery carried out

1. `GET /availability?from=…&to=…&fleetId=…` shows the free vehicles and drivers on the slot, after all
   FleetMan rules (same fleet, valid vehicle papers, licence category, no overlap, working time).
2. `POST /assignment-requests` with an `Idempotency-Key`, your `externalRef`, the slot, the mission
   (object, departure, stops) and optionally a preferred vehicle and driver. Answer `202`, status `PENDING`.
3. The fleet manager accepts or refuses it in FleetMan; FleetMan re-checks every rule at that moment.
4. FleetMan publishes `fleet.assignment-request.decided` (`ACCEPTED` with the `missionId`, or `REFUSED`
   with a `refusalCode`). You can also read `GET /assignment-requests/{id}`.
5. Follow the mission with `fleet.mission.status-changed` and `fleet.mission.stop-updated`, or
   `GET /missions/{id}`.

FleetMan keeps the last word on its resources: nothing is assigned without its agreement.

## 5. Events

Topics: `operation-events-topic` (maintenances, incidents), `fleet-mission-events` (missions, assignment
requests), `fleet-resource-events` (vehicles). Each record carries the versioned envelope
(`eventId`, `eventType`, `eventVersion`, `occurredAt`, `source`, `tenantId`, `correlationId`, `payload`)
and the headers `event-id`, `event-type`, `event-version`, `content-type`.

- Route on `eventType` + `eventVersion`; skip versions you do not know.
- De-duplicate on `eventId` (delivery is at least once).
- After a gap, re-read the state through the REST API.

Details and examples: [`fleetman-events.v1.asyncapi.yaml`](fleetman-events.v1.asyncapi.yaml) and
[`../events.md`](../events.md).

## 6. Versioning commitments

- The version is in the URL (`/api/integration/v1`) and in each event (`eventVersion`).
- Within a version FleetMan only adds optional fields, operations or events.
- A breaking change (field removed or renamed, meaning changed) creates `v2`. `v1` keeps working for at
  least six months, and client teams are told before.

## 7. Implementation status

| Item | Status |
|---|---|
| Token, fleets, vehicles, drivers, availability, missions (read), positions, incidents (read and report), KPIs | Available |
| Assignment requests, mission references, reassignment suggestions | Available |
| Events `fleet.maintenance.created`, `fleet.incident.reported` | Published today |
| Events on missions, stops, assignment requests, vehicle status | Published (Kafka) |

## 8. Open points

- Tokens are issued by FleetMan itself. If the Yowyob Kernel later issues machine tokens, FleetMan can
  accept them as well without changing this contract.
- Rate limits per client application (to be set on the API gateway).
- Expiry of an undecided assignment request (default proposed: 2 hours before the slot).
