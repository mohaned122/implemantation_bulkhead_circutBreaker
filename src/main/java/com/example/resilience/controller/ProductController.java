package com.example.resilience.controller;

import com.example.resilience.dto.ProductResponse;
import com.example.resilience.service.ProductService;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * REST controller — thin layer that delegates all logic to ProductService.
 *
 * Endpoints
 * ─────────────────────────────────────────────────────────────────────
 * GET /api/products/{id}          → sync call (Feign + CB + SemBulkhead)
 * GET /api/products/{id}/reactive → async call (WebClient + CB + SemBulkhead)
 * GET /api/products               → async batch (Feign + CB + TPBulkhead)
 * GET /api/circuit-breaker/status → diagnostic: current CB state + metrics
 */
@Slf4j
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class ProductController {

    private final ProductService         productService;
    private final CircuitBreakerRegistry circuitBreakerRegistry;

    // ── 1. Synchronous call (Feign) ─────────────────────────────────────────
    @GetMapping("/products/{id}")
    public ResponseEntity<ProductResponse> getProduct(@PathVariable Long id) {
        log.info("GET /api/products/{}", id);
        ProductResponse response = productService.getProduct(id);
        // 206 Partial Content signals degraded response to upstream caller
        return response.fromCache()
                ? ResponseEntity.status(206).body(response)
                : ResponseEntity.ok(response);
    }

    // ── 2. Reactive call (WebClient) ────────────────────────────────────────
    @GetMapping("/products/{id}/reactive")
    public Mono<ResponseEntity<ProductResponse>> getProductReactive(@PathVariable Long id) {
        log.info("GET /api/products/{}/reactive", id);
        return productService.getProductReactive(id)
                .map(response -> response.fromCache()
                        ? ResponseEntity.status(206).body(response)
                        : ResponseEntity.ok(response));
    }

    // ── 3. Async batch call (ThreadPool Bulkhead) ───────────────────────────
    @GetMapping("/products")
    public CompletableFuture<ResponseEntity<List<ProductResponse>>> getAllProducts() {
        log.info("GET /api/products (async)");
        return productService.getAllProductsAsync()
                .thenApply(products -> {
                    boolean degraded = products.stream().anyMatch(ProductResponse::fromCache);
                    return degraded
                            ? ResponseEntity.status(206).body(products)
                            : ResponseEntity.ok(products);
                });
    }

    // ── 4. Diagnostic: Circuit Breaker status ───────────────────────────────
    /**
     * Returns a snapshot of every Circuit Breaker's state and key metrics.
     * Useful for smoke-testing the CB behavior without Grafana.
     *
     * Example response:
     * {
     *   "productService": {
     *     "state": "OPEN",
     *     "failureRate": "60.0%",
     *     "bufferedCalls": 10,
     *     "failedCalls": 6,
     *     "notPermittedCalls": 42
     *   }
     * }
     */
    @GetMapping("/circuit-breaker/status")
    public ResponseEntity<Map<String, Object>> circuitBreakerStatus() {
        Map<String, Object> statusMap = new HashMap<>();

        circuitBreakerRegistry.getAllCircuitBreakers().forEach(cb -> {
            CircuitBreaker.Metrics metrics = cb.getMetrics();
            Map<String, Object> cbInfo = new HashMap<>();
            cbInfo.put("state",             cb.getState().name());
            cbInfo.put("failureRate",       metrics.getFailureRate() + "%");
            cbInfo.put("slowCallRate",      metrics.getSlowCallRate() + "%");
            cbInfo.put("bufferedCalls",     metrics.getNumberOfBufferedCalls());
            cbInfo.put("failedCalls",       metrics.getNumberOfFailedCalls());
            cbInfo.put("successfulCalls",   metrics.getNumberOfSuccessfulCalls());
            cbInfo.put("notPermittedCalls", metrics.getNumberOfNotPermittedCalls());
            statusMap.put(cb.getName(), cbInfo);
        });

        return ResponseEntity.ok(statusMap);
    }

    // ── 5. Force state transitions (for demo / testing only!) ───────────────
    /**
     * Forces the named circuit breaker into a specific state.
     *
     * ⚠️  NEVER expose this in production. Protected here only for the demo.
     *
     * Usage:
     *   POST /api/circuit-breaker/productService/state?target=OPEN
     *   POST /api/circuit-breaker/productService/state?target=CLOSED
     *   POST /api/circuit-breaker/productService/state?target=HALF_OPEN
     */
    @PostMapping("/circuit-breaker/{name}/state")
    public ResponseEntity<Map<String, String>> forceState(
            @PathVariable String name,
            @RequestParam String target) {

        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker(name);
        switch (target.toUpperCase()) {
            case "OPEN"      -> cb.transitionToOpenState();
            case "CLOSED"    -> cb.transitionToClosedState();
            case "HALF_OPEN" -> cb.transitionToHalfOpenState();
            default -> { return ResponseEntity.badRequest()
                    .body(Map.of("error", "Unknown state: " + target)); }
        }
        log.warn("⚡ CB [{}] manually forced to {} (demo only)", name, target);
        return ResponseEntity.ok(Map.of(
                "circuitBreaker", name,
                "newState", cb.getState().name()
        ));
    }
}
