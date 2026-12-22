# discovery-server

Spring Cloud Netflix Eureka service registry for FleetMan and the other YowLink services.

- Spring Boot 4.0.9, Spring Cloud 2025.1.4, Java 21
- Default port: `8761` (dashboard at http://localhost:8761, registry API at `/eureka/`)
- Health: `GET /actuator/health`

## Run

```bash
./mvnw spring-boot:run
# or
./mvnw package && java -jar target/discovery-server-0.0.1-SNAPSHOT.jar
```

## Environment variables

| Variable | Default | Purpose |
|---|---|---|
| `EUREKA_PORT` | `8761` | HTTP port |
| `EUREKA_HOSTNAME` | `localhost` | Hostname advertised by the registry |
| `EUREKA_SELF_PRESERVATION` | `false` | Keep `false` in dev so dead instances are evicted quickly; set `true` in production |
| `EUREKA_EVICTION_INTERVAL_MS` | `10000` | Eviction timer period |

## Docker

```bash
docker build -t fleetman/discovery-server .
docker run -p 8761:8761 fleetman/discovery-server
```

See `docs/architecture.md` at the repository root for the full topology.
