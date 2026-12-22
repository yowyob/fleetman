# api-gateway

Spring Cloud Gateway (reactive WebFlux server) in front of the FleetMan services.

- Spring Boot 4.0.9, Spring Cloud 2025.1.4, Java 21
- Default port: `8090` (`8080` is avoided on purpose)
- Health: `GET /actuator/health`, route list: `GET /actuator/gateway/routes`

## Routes

| Gateway path | Target | Notes |
|---|---|---|
| `/api/**` | `fleet-service` | REST API, headers (incl. `Authorization`) and query strings forwarded as is |
| `/v3/api-docs/**`, `/swagger-ui/**`, `/swagger-ui.html`, `/webjars/**` | `fleet-service` | OpenAPI / Swagger UI |
| `/fleet-service/actuator/health` | `fleet-service` `/actuator/health` | Prefixed because the gateway owns `/actuator/**` |

The target is `lb://fleet-service` (Eureka) by default and `http://localhost:8081` with the
`local-static` profile.

## Run

```bash
# Without Eureka, against the fleet service on 8081
./mvnw spring-boot:run -Dspring-boot.run.profiles=local-static

# With Eureka (discovery-server on 8761, fleet-service started with EUREKA_ENABLED=true)
./mvnw spring-boot:run
```

## Environment variables

| Variable | Default | Purpose |
|---|---|---|
| `GATEWAY_PORT` | `8090` | HTTP port |
| `EUREKA_ENABLED` | `true` (`false` in `local-static`) | Register with and resolve services through Eureka |
| `EUREKA_URL` | `http://localhost:8761/eureka/` | Eureka server URL |
| `EUREKA_PREFER_IP` | `true` | Advertise the IP address instead of the hostname |
| `FLEET_SERVICE_URI` | `lb://fleet-service` (`http://localhost:8081` in `local-static`) | Target of the fleet routes |
| `GATEWAY_CORS_ALLOWED_ORIGINS` | `http://localhost:3001,http://127.0.0.1:3001,http://192.168.*.*:3001` | Comma-separated allowed origins or origin patterns |
| `GATEWAY_CONNECT_TIMEOUT_MS` | `5000` | Connect timeout to the backends |
| `GATEWAY_RESPONSE_TIMEOUT` | `60s` | Response timeout |
| `GATEWAY_DISCOVERY_LOCATOR` | `false` | Expose every registered service at `/<service-id>/**` |

## Docker

```bash
docker build -t fleetman/api-gateway .
docker run -p 8090:8090 -e EUREKA_URL=http://discovery-server:8761/eureka/ fleetman/api-gateway
```

See `docs/architecture.md` at the repository root for the full topology.
