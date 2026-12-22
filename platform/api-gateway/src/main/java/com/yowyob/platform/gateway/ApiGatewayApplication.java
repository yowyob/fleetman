package com.yowyob.platform.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Single entry point for the web and mobile clients. Routes are declared in
 * application.yml and resolved through Eureka (lb://service-id), or through a static
 * URL with the "local-static" profile.
 */
@SpringBootApplication
public class ApiGatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(ApiGatewayApplication.class, args);
    }
}
