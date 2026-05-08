package com.example.resilience;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;

/**
 * Entry point.
 *
 * @EnableFeignClients scans for interfaces annotated with @FeignClient
 * and generates proxy implementations at startup.
 *
 * Resilience4j beans (CircuitBreakerRegistry, BulkheadRegistry, etc.)
 * are auto-configured by resilience4j-spring-boot3 via application.yml.
 */
@SpringBootApplication
@EnableFeignClients
public class Resilience4jDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(Resilience4jDemoApplication.class, args);
    }
}
