package com.yowyob.platform.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.test.context.ActiveProfiles;

class ApiGatewayApplicationTests {

    private static Map<String, String> routeTargets(RouteLocator routeLocator) {
        List<Route> routes = routeLocator.getRoutes().collectList().block();
        assertThat(routes).isNotNull();
        return routes.stream().collect(Collectors.toMap(Route::getId, r -> r.getUri().toString()));
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = "EUREKA_ENABLED=false")
    class DefaultProfile {

        @Autowired
        private RouteLocator routeLocator;

        @Test
        void fleetRoutesTargetTheRegistry() {
            assertThat(routeTargets(routeLocator))
                    .containsEntry("fleet-api", "lb://fleet-service")
                    .containsEntry("fleet-api-docs", "lb://fleet-service")
                    .containsEntry("fleet-health", "lb://fleet-service");
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    @ActiveProfiles("local-static")
    class LocalStaticProfile {

        @Autowired
        private RouteLocator routeLocator;

        @Test
        void fleetRoutesTargetTheStaticUrl() {
            assertThat(routeTargets(routeLocator))
                    .containsEntry("fleet-api", "http://localhost:8081")
                    .containsEntry("fleet-api-docs", "http://localhost:8081")
                    .containsEntry("fleet-health", "http://localhost:8081");
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = "FLEET_SERVICE_URI=http://localhost:1")
    @ActiveProfiles("local-static")
    class UpstreamDown {

        @org.springframework.beans.factory.annotation.Value("${local.server.port}")
        private int port;

        @Test
        void refusedConnectionIsAnsweredWith503() throws Exception {
            java.net.http.HttpResponse<String> response = java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create("http://localhost:" + port + "/api/v1/anything")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(503);
        }
    }
}
