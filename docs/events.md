# FleetMan Kafka event catalogue

FleetMan (YowLink group G4) exchanges events with the other YowLink systems over Kafka.
This document lists every topic FleetMan uses, the events on it, their current version and payload
schema, and the rules for evolving them.

Code: `src/main/java/com/yowyob/fleet/infrastructure/messaging/` (envelope, codec, publisher, consumer helper),
`EventTypes` holds the authoritative list of event types and current versions.

## 1. Topics overview

| Topic (property, default) | Direction | Event types | Current version | Producer | Consumer |
|---|---|---|---|---|---|
| `application.kafka.topics.operation-events` (`operation-events-topic`) | FleetMan out, FleetMan in | `fleet.maintenance.created`, `fleet.incident.reported` | 1 | FleetMan (`KafkaOperationEventAdapter`) | FleetMan (`OperationEventConsumer`), open to G1/G6 |
| `application.kafka.topics.kernel-events` (`iwm.events.business`) | in | `core.organization.suspended`, `core.resource.status-changed`, `core.actor.deactivated` (legacy names `ORGANIZATION_SUSPENDED`, `RESOURCE_STATUS_CHANGED`, `ACTOR_DEACTIVATED`) | 1 (legacy unversioned accepted) | Kernel RT-Comops / G1 central core | FleetMan (`KernelEventConsumer`) |
| `application.kafka.topics.mission-events` (`fleet-mission-events`) | out | `fleet.mission.status-changed`, `fleet.mission.stop-updated`, `fleet.assignment-request.decided` | 1 | FleetMan (`KafkaIntegrationEventAdapter`) | client applications (contract `docs/api-contracts/fleetman-events.v1.asyncapi.yaml`) |
| `application.kafka.topics.resource-events` (`fleet-resource-events`) | out | `fleet.vehicle.status-changed` | 1 | FleetMan (`KafkaIntegrationEventAdapter`) | client applications |
| `application.kafka.topics.geofence-alerts` (`geofence-alerts-topic`) | reserved | none yet | n/a | none | none |

Activation:

- Producing: `application.kafka.mode` (`KAFKA_MODE`, default `fake`). `fake` only logs events, `real`
  publishes them on Kafka. `application.kafka.publish-timeout` (default `5s`) bounds every publish.
- `OperationEventConsumer`: active when `spring.kafka.bootstrap-servers` is set and the Kafka
  auto-configuration is enabled. The default `local` profile disables it (and sets an empty bootstrap
  list), so `KAFKA_MODE=real` alone only produces. To produce and consume against the local broker
  (`docker compose up -d fleet-kafka`, `localhost:9092`), run with
  `SPRING_PROFILES_ACTIVE=integration,demo KAFKA_MODE=real`.
- `KernelEventConsumer`: `application.kafka.kernel-events.enabled` (`KAFKA_KERNEL_EVENTS_ENABLED`).

## 2. Envelope (version 1)

Every event FleetMan produces is wrapped in this envelope. The record key is the business entity id
(maintenance id, incident id) so that all events about one entity stay ordered in one partition.

| Field | Type | Required | Description |
|---|---|---|---|
| `eventId` | string (UUID) | yes | Unique id of this occurrence. Consumers can de-duplicate on it. |
| `eventType` | string | yes | Dotted name `<domain>.<entity>.<fact>`, e.g. `fleet.incident.reported`. |
| `eventVersion` | integer | yes | Major version of the payload schema, starts at 1. |
| `occurredAt` | string (ISO-8601, UTC) | yes | When the business fact happened, e.g. `2026-11-06T08:30:00Z`. |
| `source` | string | yes | Producing system. Always `fleetman` for FleetMan events. |
| `tenantId` | string (UUID) | no | Tenant owning the event. In FleetMan this is the fleet manager account, which represents the company. |
| `correlationId` | string | no | Ties together events or requests belonging to one flow. |
| `payload` | object | yes | Event-specific data (see section 3). |

Optional fields are omitted when empty. Unknown fields must be ignored by consumers.

Kafka record headers set on every produced record:

| Header | Value |
|---|---|
| `event-id` | same as `eventId` |
| `event-type` | same as `eventType` |
| `event-version` | same as `eventVersion`, as text (`"1"`) |
| `content-type` | `application/json` |
| `correlation-id` | same as `correlationId`, only when present |

The headers let consumers route or filter without parsing the body. When the body and the header
disagree, the body wins. Produced records no longer carry the Spring `__TypeId__` header (Java class
names are not a contract between groups).

## 3. Events produced by FleetMan

### 3.1 `fleet.maintenance.created` v1

Published after a maintenance is created (planned, recorded, or requested by a driver).
Topic: `operation-events-topic`. Key: `maintenanceId`.

| Payload field | Type | Nullable | Description |
|---|---|---|---|
| `maintenanceId` | UUID | no | Maintenance id |
| `subject` | string | yes | Short description |
| `vehicleId` | UUID | no | Vehicle concerned |
| `vehicleRegistration` | string | yes | Licence plate |
| `driverId` | UUID | yes | Driver concerned, if any |
| `fleetManagerId` | UUID | yes | Manager to notify (also used as `tenantId`) |

```json
{
  "eventId": "6f1c2a44-0d1e-4c55-9b0e-3f6f3a1b2c01",
  "eventType": "fleet.maintenance.created",
  "eventVersion": 1,
  "occurredAt": "2026-11-06T08:30:00Z",
  "source": "fleetman",
  "tenantId": "0b8e5f3a-6a0c-4f39-8f8c-1d2b3c4d5e6f",
  "payload": {
    "maintenanceId": "2a7d9b10-1111-4a2b-9c3d-4e5f60718293",
    "subject": "Vidange 15 000 km",
    "vehicleId": "9c1e2d3f-2222-4b5c-8d9e-0f1a2b3c4d5e",
    "vehicleRegistration": "LT-123-AB",
    "driverId": null,
    "fleetManagerId": "0b8e5f3a-6a0c-4f39-8f8c-1d2b3c4d5e6f"
  }
}
```

### 3.2 `fleet.incident.reported` v1

Published after an incident is declared. Topic: `operation-events-topic`. Key: `incidentId`.

| Payload field | Type | Nullable | Description |
|---|---|---|---|
| `incidentId` | UUID | no | Incident id |
| `incidentType` | string | no | Incident type enum name (e.g. `ACCIDENT`, `BREAKDOWN`, `THEFT`) |
| `severity` | string | no | Severity enum name (`LOW`, `MEDIUM`, `HIGH`, `CRITICAL`) |
| `vehicleId` | UUID | no | Vehicle concerned |
| `vehicleRegistration` | string | yes | Licence plate |
| `driverId` | UUID | yes | Driver concerned, if any |
| `fleetManagerId` | UUID | yes | Manager to notify (also used as `tenantId`) |
| `isCritical` | boolean | no | True when severity is `HIGH` or `CRITICAL` |

```json
{
  "eventId": "c3d4e5f6-3333-4c5d-8e9f-a0b1c2d3e4f5",
  "eventType": "fleet.incident.reported",
  "eventVersion": 1,
  "occurredAt": "2026-11-06T09:12:45Z",
  "source": "fleetman",
  "tenantId": "0b8e5f3a-6a0c-4f39-8f8c-1d2b3c4d5e6f",
  "payload": {
    "incidentId": "d4e5f6a7-4444-4d5e-9f0a-b1c2d3e4f5a6",
    "incidentType": "ACCIDENT",
    "severity": "HIGH",
    "vehicleId": "9c1e2d3f-2222-4b5c-8d9e-0f1a2b3c4d5e",
    "vehicleRegistration": "LT-123-AB",
    "driverId": "e5f6a7b8-5555-4e6f-8a1b-c2d3e4f5a6b7",
    "fleetManagerId": "0b8e5f3a-6a0c-4f39-8f8c-1d2b3c4d5e6f",
    "isCritical": true
  }
}
```

FleetMan itself consumes both events in `OperationEventConsumer` to send the push notification to the
fleet manager (template 8 for maintenance, 9 for an incident, 10 for a critical incident).

### 3.3 Events for client applications (missions, stops, assignment requests, vehicles) v1

Payloads, enums and examples: `docs/api-contracts/fleetman-events.v1.asyncapi.yaml` (source of truth).
For these events `tenantId` is the **company** id (`fleet.companies.id`, the one the Integration API uses),
and `correlationId` is the one of the assignment request the mission comes from, if any.

| Event | Topic / key | Raised when |
|---|---|---|
| `fleet.mission.status-changed` | mission events / mission id | departure, arrival (all stops closed or global arrival), reopening (stop added after arrival), return (COMPLETED), cancellation, MISSED (planning job), interruption by a serious incident and resumption (status kept, `interrupted` + incident id in `reason`) |
| `fleet.mission.stop-updated` | mission events / **mission id** (ordered with the mission) | stop ARRIVED, COMPLETED (also the stops closed by a global arrival), FAILED (`failureReason` = reason code), SKIPPED (by the manager, or left open at the return) |
| `fleet.assignment-request.decided` | mission events / request id | decision on an assignment request (published by the assignment request services) |
| `fleet.vehicle.status-changed` | resource events / vehicle id | departure / return of a mission, workshop in / out, immobilisation and release by an incident, manual status change, retirement, Kernel `core.resource.status-changed`. `reason`: `mission:<id>`, `incident:<id>`, `maintenance:<id>`, `kernel`, or the reason typed by the manager |

How they are raised: services report each state change to `IntegrationEventRecorder`, which publishes it
**after the commit** of the current transaction (nothing on rollback), in the background, with the context
(mission, fleet, company, request, external references, plate) read in one batch per transaction. Only the
contract statuses are published and a change without a real change is ignored.

## 4. Events consumed by FleetMan

### 4.1 Kernel / central core events (`iwm.events.business`)

FleetMan updates its local projections from these events. Handlers only set a state (deactivate an
account, set a vehicle status), so processing the same event twice is harmless.

| Event type (v1 name / legacy name) | Payload fields | Effect in FleetMan |
|---|---|---|
| `core.organization.suspended` / `ORGANIZATION_SUSPENDED` | `entityId` (Kernel organization UUID) | Deactivates the manager account of the matching fleet |
| `core.resource.status-changed` / `RESOURCE_STATUS_CHANGED` | `entityId` (Kernel resource UUID), `status` (string) | Updates the matching vehicle status |
| `core.actor.deactivated` / `ACTOR_DEACTIVATED` | `entityId` (Kernel actor UUID) | Deactivates the matching driver account |

Accepted formats:

Legacy (current Kernel format, unversioned):

```json
{ "type": "RESOURCE_STATUS_CHANGED", "entityId": "9c1e2d3f-...", "payload": { "status": "AVAILABLE" } }
```

Envelope v1 (proposed to G1, the event-specific fields sit next to `entityId` in `payload`):

```json
{
  "eventId": "f6a7b8c9-6666-4f70-9b2c-d3e4f5a6b7c8",
  "eventType": "core.resource.status-changed",
  "eventVersion": 1,
  "occurredAt": "2026-11-06T10:00:00Z",
  "source": "core",
  "payload": { "entityId": "9c1e2d3f-...", "status": "AVAILABLE" }
}
```

Other event types on this topic are ignored (logged at trace level).

## 5. Consumer behaviour

All FleetMan listeners receive the raw JSON text (`StringDeserializer` override on the listener) and
decode it with `EventCodec`, so a bad record can never make the container fail in a loop.

1. A JSON object with `eventType` and `payload` is an envelope. Its version is taken from
   `eventVersion`, or from the `event-version` header when the body has none. Values such as `"1"`,
   `"1.0"` or `"v1"` are read as major version 1.
2. Any other JSON object is a legacy unversioned payload (version 0). Its type comes from the
   `event-type` header, else from the legacy Spring `__TypeId__` header, else from its shape
   (`maintenanceId` / `incidentId` for operation events, `type` for Kernel events).
3. Supported: legacy payloads and majors 1 up to the consumer's maximum (currently 1 everywhere).
4. Unsupported major version: logged at WARN with type, version, event id, topic, partition and
   offset, then skipped. The offset is committed, nothing is retried.
5. Invalid JSON, non-object bodies, invalid UUIDs or dates, or payloads that do not match the
   expected schema: logged at WARN and skipped.
6. Unknown event types: logged at DEBUG/TRACE and skipped.

There is no dead-letter topic yet: rejected records are only logged (see open points).

## 6. Producer behaviour

`VersionedEventPublisher` is the single entry point for producing events:

- builds the envelope (fresh `eventId`, `occurredAt = now`, `source = fleetman`) and the headers;
- sends with a timeout (`application.kafka.publish-timeout`, default 5 s). The producer's
  `max.block.ms` follows the same value and the send runs off the Netty event loop, so a broker that is
  down never blocks request threads (without this, `send()` waited 60 s for metadata);
- never emits an error: failures and timeouts are logged at ERROR and swallowed. Business services
  additionally subscribe to the publish separately from the main flow, so a Kafka outage never blocks
  or fails a user operation.

To add an event: add its type and version to `EventTypes`, call
`publisher.publish(topic, key, type, version, tenantId, payload)`, document it here.

## 7. Compatibility rules

- **Additive change, same major version.** Adding an optional payload field, adding an envelope
  field, adding a new event type or a new enum value that consumers may ignore. Consumers must
  ignore unknown fields (the shared `EventCodec` mapper does) and must not fail on missing optional
  fields.
- **Breaking change, new major version.** Removing or renaming a field, changing a field type or
  meaning, making an optional field required, changing the record key. The producer then publishes
  `eventVersion = N+1`.
- **Parallel support period.** During a breaking change the producer publishes both version N and
  N+1 (same topic, same key, distinguished by `event-version`) until every known consumer (G1, G2,
  G3, G6 and FleetMan) supports N+1, with at least one release overlap. Consumers add support for
  N+1 before the producer switches, then drop N after the period.
- Event type names never change meaning; a renamed event is a new type.
- Legacy unversioned payloads are still accepted by FleetMan consumers for backward compatibility.
  New producers must always use the envelope.

## 8. Open points

- G1 (central core) still publishes the legacy Kernel shape. The v1 names and payload above are a
  proposal to agree with G1.
- No dead-letter topic: unsupported or malformed records are logged and skipped. A `<topic>.DLT`
  could be added later through `VersionedEventPublisher`.
- `geofence-alerts-topic` is declared but unused: geofence alerts are produced by G3 and read by
  FleetMan through its REST API. `GeofenceAlertEventPublisherAdapter` is dead commented-out code (a
  copy of an "offer created" publisher referring to classes that do not exist) and was not re-enabled.
- `KafkaConfig` builds the reactive producer from `spring.kafka.bootstrap-servers` only, so the SASL
  settings of the production profile (`spring.kafka.properties.*`) are not applied to producing.
- `OperationEventConsumer` is not idempotent for the push notification (a redelivered event sends
  the push again). `eventId` makes de-duplication possible if needed.
