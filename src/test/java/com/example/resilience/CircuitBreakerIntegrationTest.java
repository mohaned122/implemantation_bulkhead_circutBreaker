package com.example.resilience;

import com.example.resilience.dto.ProductResponse;
import com.example.resilience.service.ProductService;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test — Circuit Breaker lifecycle:
 *
 * Phase 1: N calls succeed → CB stays CLOSED
 * Phase 2: N calls fail (5xx) → CB trips to OPEN
 * Phase 3: Calls while OPEN → immediate fallback, no HTTP call made
 * Phase 4: Force HALF_OPEN → probe calls attempted
 * Phase 5: Probe calls succeed → CB returns to CLOSED
 *
 * We use WireMock to simulate the downstream Product Service and assert
 * on both circuit breaker state AND the response content.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CircuitBreakerIntegrationTest {

    static WireMockServer wireMock;

    @Autowired
    ProductService productService;
    @Autowired
    CircuitBreakerRegistry circuitBreakerRegistry;

    // ── WireMock setup ──────────────────────────────────────────────────────

    @BeforeAll
    static void startWireMock() {
        wireMock = new WireMockServer(WireMockConfiguration.options().port(9090));
        wireMock.start();
        WireMock.configureFor("localhost", 9090);
    }

    @AfterAll
    static void stopWireMock() {
        wireMock.stop();
    }

    @BeforeEach
    void resetWireMock() {
        wireMock.resetAll();
        // Also reset CB state between tests so they are independent
        circuitBreakerRegistry.circuitBreaker("productService")
                .transitionToClosedState();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("clients.product-service.url", () -> "http://localhost:9090");
    }

    // ── Test 1: Happy path — CB stays CLOSED ────────────────────────────────

    @Test
    @Order(1)
    void whenDownstreamIsHealthy_circuitBreakerStaysClosed() {
        // Arrange: downstream returns 200 OK
        stubFor(get(urlEqualTo("/api/products/1"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "id": 1,
                                  "name": "Widget A",
                                  "category": "Widgets",
                                  "price": 9.99,
                                  "fromCache": false
                                }
                                """)));

        // Act: make 5 successful calls (= minimum-number-of-calls)
        for (int i = 0; i < 5; i++) {
            ProductResponse response = productService.getProduct(1L);
            assertThat(response.fromCache()).isFalse();
            assertThat(response.name()).isEqualTo("Widget A");
        }

        // Assert: circuit is still CLOSED
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("productService");
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(cb.getMetrics().getNumberOfFailedCalls()).isZero();
    }

    // ── Test 2: Repeated failures trip the circuit OPEN ──────────────────────

    @Test
    @Order(2)
    void whenDownstreamFails_circuitBreakerOpensAfterThreshold() {
        // Arrange: downstream returns 500 for all calls
        stubFor(get(urlPathMatching("/api/products/.*"))
                .willReturn(aResponse()
                        .withStatus(500)
                        .withBody("{\"error\": \"Internal Server Error\"}")));

        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("productService");

        // Act: drive enough failures to exceed the threshold
        // sliding-window=10, min-calls=5, failure-threshold=50%
        // → After 5 calls with ≥3 failures, the CB should OPEN
        int failureCount = 0;
        for (int i = 0; i < 10; i++) {
            ProductResponse response = productService.getProduct((long) i);
            if (response.fromCache()) {
                failureCount++;
            }
        }

        // Assert: CB has opened (state = OPEN)
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(cb.getMetrics().getFailureRate()).isGreaterThanOrEqualTo(50.0f);
        System.out.printf("✅ CB opened after failure rate reached %.1f%%%n",
                cb.getMetrics().getFailureRate());
    }

    // ── Test 3: While OPEN, calls are rejected without hitting downstream ──

    @Test
    @Order(3)
    void whenCircuitIsOpen_callsAreRejectedImmediately() {
        // Arrange: force OPEN state
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("productService");
        cb.transitionToOpenState();

        // Also stub — but it should NEVER be called when CB is open
        stubFor(get(urlPathMatching("/api/products/.*"))
                .willReturn(aResponse().withStatus(200)
                        .withBody("{\"id\":99,\"name\":\"Should not be reached\"}")));

        // Act
        ProductResponse response = productService.getProduct(99L);

        // Assert: got fallback, downstream was never called
        assertThat(response.fromCache()).isTrue();
        assertThat(response.degradedReason()).contains("Circuit");
        verify(0, getRequestedFor(urlPathMatching("/api/products/.*"))); // 0 actual HTTP calls
        System.out.println("✅ CB OPEN: no downstream call made, fallback returned");
    }

    // ── Test 4: HALF_OPEN → CLOSED on success ─────────────────────────────

    @Test
    @Order(4)
    void whenCircuitIsHalfOpen_successfulProbeClosesCircuit() {
        // Arrange: force HALF_OPEN, downstream now healthy
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("productService");
        cb.transitionToOpenState();
        cb.transitionToHalfOpenState();

        stubFor(get(urlPathMatching("/api/products/.*"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"id":1,"name":"Widget Recovered","category":"Widgets",
                                 "price":9.99,"fromCache":false}
                                """)));

        // Act: permitted-number-of-calls-in-half-open-state = 3
        for (int i = 0; i < 3; i++) {
            ProductResponse response = productService.getProduct(1L);
            assertThat(response.fromCache()).isFalse();
        }

        // Assert: all probes succeeded → CB transitions to CLOSED
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        System.out.println("✅ CB HALF_OPEN → CLOSED after successful probe calls");
    }

    // ── Test 5: HALF_OPEN → OPEN on failure ──────────────────────────────

    @Test
    @Order(5)
    void whenCircuitIsHalfOpen_failingProbeReopensCircuit() {
        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("productService");
        cb.transitionToOpenState();
        cb.transitionToHalfOpenState();

        // Downstream still failing
        stubFor(get(urlPathMatching("/api/products/.*"))
                .willReturn(aResponse().withStatus(503)));

        // configured probes in HALF_OPEN = 3, so consume all probe slots
        for (int i = 0; i < 3; i++) {
            ProductResponse response = productService.getProduct(1L);
            assertThat(response.fromCache()).isTrue();
        }

        // Assert: failed probe window re-opens the circuit
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        System.out.println("✅ CB HALF_OPEN → OPEN after failed probe calls");
    }
}
