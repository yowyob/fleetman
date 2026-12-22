# FleetMan platform architecture

FleetMan is one of the YowLink services. Clients never call a service directly: they go
through an **API gateway**, which resolves the target service through a **Eureka service
registry**.

## Topology

```mermaid
flowchart LR
    web["Web front<br/>(Next.js, :3001)"]
    mobile["Mobile app"]
    gw["api-gateway<br/>Spring Cloud Gateway<br/>:8090"]
    eureka[("discovery-server<br/>Eureka<br/>:8761")]
    fleet["fleet-service<br/>Spring Boot WebFlux<br/>:8081"]
    others["Other YowLink services<br/>(G1..G6)"]
    db[("PostgreSQL :5433<br/>Redis :6380<br/>Kafka :9092")]
    kernel["Kernel RT-Comops<br/>(auth, organizations)"]

    web -->|HTTPS / REST + Bearer| gw
    mobile -->|HTTPS / REST + Bearer| gw
    gw -->|lb://fleet-service| fleet
    gw -.->|fetch registry| eureka
    fleet -.->|register + heartbeat| eureka
    others -.->|register + heartbeat| eureka
    gw -->|lb://service-id| others
    fleet --> db
    fleet --> kernel
```

| Component | Location | Default port | Service id in Eureka |
|---|---|---|---|
| discovery-server | `platform/discovery-server` | 8761 | (not registered) |
| api-gateway | `platform/api-gateway` | 8090 | `api-gateway` |
| fleet-service | repository root | 8081 | `fleet-service` |

Port 8080 is left free on purpose (often used by other tools on the dev machines).

## Gateway routes

| Gateway path | Target | Notes |
|---|---|---|
| `/api/**` | `fleet-service` | All headers (including `Authorization`) and query strings are forwarded unchanged |
| `/v3/api-docs/**`, `/swagger-ui/**`, `/swagger-ui.html`, `/webjars/**` | `fleet-service` | OpenAPI / Swagger UI |
| `/fleet-service/actuator/health` | `fleet-service` `/actuator/health` | Prefixed, the gateway owns `/actuator/**` |
| `/actuator/health`, `/actuator/gateway/routes` | the gateway itself | Health and route list |

Cross-cutting behaviour of the gateway:

- **CORS** is handled at the gateway (preflight answered there). Allowed origins come from
  `GATEWAY_CORS_ALLOWED_ORIGINS` (comma-separated, origin patterns allowed). Duplicated CORS
  headers coming from a backend are removed (`DedupeResponseHeader`).
- **Timeouts**: connect 5 s, response 60 s (both configurable).
- **Streaming**: the gateway is reactive and streams responses as they arrive. No FleetMan
  endpoint uses SSE today; a future streaming route should set the route metadata
  `response-timeout: -1` so the global response timeout does not cut it.
- `X-Forwarded-*` headers are not added by default (Spring Cloud Gateway 2025.x only adds them
  when `spring.cloud.gateway.server.webflux.trusted-proxies` is set). The fleet service builds
  its public Swagger URL from `FLEET_SERVER_URL`, so this is not needed today.

## Environment variables

### discovery-server

| Variable | Default | Purpose |
|---|---|---|
| `EUREKA_PORT` | `8761` | HTTP port |
| `EUREKA_HOSTNAME` | `localhost` | Advertised hostname |
| `EUREKA_SELF_PRESERVATION` | `false` | `false` in dev (fast eviction), `true` in production |
| `EUREKA_EVICTION_INTERVAL_MS` | `10000` | Eviction timer period |

### api-gateway

| Variable | Default | Purpose |
|---|---|---|
| `GATEWAY_PORT` | `8090` | HTTP port |
| `EUREKA_ENABLED` | `true` (`false` with profile `local-static`) | Use the registry |
| `EUREKA_URL` | `http://localhost:8761/eureka/` | Registry URL |
| `EUREKA_PREFER_IP` | `true` | Advertise the IP address |
| `FLEET_SERVICE_URI` | `lb://fleet-service` (`http://localhost:8081` with `local-static`) | Fleet routes target |
| `GATEWAY_CORS_ALLOWED_ORIGINS` | `http://localhost:3001,http://127.0.0.1:3001,http://192.168.*.*:3001` | Allowed origins |
| `GATEWAY_CONNECT_TIMEOUT_MS` | `5000` | Connect timeout |
| `GATEWAY_RESPONSE_TIMEOUT` | `60s` | Response timeout |
| `GATEWAY_DISCOVERY_LOCATOR` | `false` | Expose every registered service at `/<service-id>/**` |

### fleet-service (root project)

| Variable | Default | Purpose |
|---|---|---|
| `EUREKA_ENABLED` | `false` | Register with Eureka. When `false` the service behaves exactly as before |
| `EUREKA_URL` | `http://localhost:8761/eureka/` | Registry URL |
| `EUREKA_PREFER_IP` | `true` | Advertise the IP address |

## Running locally

Each platform project is a standalone Maven project with its own wrapper (Java 21+).

### Without Eureka (simplest)

The fleet service runs as usual on 8081; the gateway forwards to it through a static URL.

```bash
# fleet service: unchanged (./run_local.sh or ./mvnw spring-boot:run)
cd platform/api-gateway
./mvnw spring-boot:run -Dspring-boot.run.profiles=local-static
curl http://localhost:8090/api/v1/public/subscription-plans
```

### With Eureka

```bash
# 1. Registry
cd platform/discovery-server && ./mvnw spring-boot:run          # http://localhost:8761

# 2. Fleet service, registered as "fleet-service"
EUREKA_ENABLED=true ./mvnw spring-boot:run                      # from the repository root

# 3. Gateway, resolving lb://fleet-service through Eureka
cd platform/api-gateway && ./mvnw spring-boot:run
```

The front then uses `http://localhost:8090` as its API base URL instead of
`http://localhost:8081`.

### With Docker Compose

```bash
docker compose --profile platform up -d discovery-server api-gateway
```

The `platform` profile is optional; `docker compose up` still starts only the database,
Redis and Kafka. The fleet service keeps running on the host. Start it with
`EUREKA_ENABLED=true` so it registers with the containerised registry (it advertises its
LAN IP, which the gateway container can reach), or set
`FLEET_SERVICE_URI=http://host.docker.internal:8081` to bypass the registry.

## Registering other YowLink services (G1..G6)

Any service of the YowLink ecosystem joins the platform the same way as fleet-service:

1. Add the `spring-cloud-starter-netflix-eureka-client` dependency (Spring Cloud BOM).
2. Give it a stable, lower-case service id: `spring.application.name=<service-id>`
   (for example `payment-service`, `notification-service`, `geofence-service`).
3. Point it to the registry: `eureka.client.service-url.defaultZone=${EUREKA_URL}`.
4. Declare a route in `platform/api-gateway/src/main/resources/application.yml`, for example:

   ```yaml
   - id: payment-api
     uri: lb://payment-service
     predicates:
       - Path=/payment/api/**
     filters:
       - StripPrefix=1
   ```

   For quick experiments, `GATEWAY_DISCOVERY_LOCATOR=true` exposes every registered service
   at `/<service-id>/**` without declaring routes.

Services not written with Spring can still register through the Eureka REST API
(`POST /eureka/apps/<SERVICE-ID>` then periodic heartbeats), or be routed with a static URI.
