package com.example.resilience.mock;

import com.example.resilience.dto.ProductResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Embedded mock of the downstream Product Service.
 *
 * Enabled only when mock.downstream.enabled=true (set in application.yml).
 * This lets the app run 100% standalone — no real product-service needed.
 *
 * Behaviour modes (controlled via POST /mock/downstream/mode):
 *
 * healthy → returns 200 with a real-looking product (default)
 * flaky → alternates 200 / 500 on every other call
 * failing → always returns 500 (simulates total outage)
 * slow → sleeps 4s before responding (triggers slow-call CB threshold)
 *
 * Because this runs on the SAME port (8080), we isolate it under /mock-api
 * so it never conflicts with public API endpoints exposed by ProductController.
 */
@Slf4j
@RestController
@RequestMapping("/mock-api")
@ConditionalOnProperty(name = "mock.downstream.enabled", havingValue = "true", matchIfMissing = true)
public class MockDownstreamController {

    private volatile String mode = "healthy";
    private final AtomicInteger callCount = new AtomicInteger(0);

    private static final Map<Long, ProductResponse> CATALOGUE = Map.of(
            1L,
            ProductResponse.builder().id(1L).name("Ergonomic Keyboard").category("Electronics").price(129.99)
                    .fromCache(false).build(),
            2L,
            ProductResponse.builder().id(2L).name("Standing Desk").category("Furniture").price(599.00).fromCache(false)
                    .build(),
            3L,
            ProductResponse.builder().id(3L).name("USB-C Hub").category("Electronics").price(49.99).fromCache(false)
                    .build(),
            4L,
            ProductResponse.builder().id(4L).name("Monitor Arm").category("Accessories").price(89.00).fromCache(false)
                    .build(),
            5L, ProductResponse.builder().id(5L).name("Webcam HD").category("Electronics").price(79.99).fromCache(false)
                    .build());

    // ── Product endpoints (called by Feign + WebClient) ───────────────────

    @GetMapping("/api/products/{id}")
    public ResponseEntity<ProductResponse> getProduct(@PathVariable Long id) throws InterruptedException {
        int call = callCount.incrementAndGet();
        log.info("[MOCK] GET /api/products/{} — mode={}, call#{}", id, mode, call);

        return switch (mode) {
            case "failing" -> {
                log.warn("[MOCK] Simulating 500 failure for call#{}", call);
                yield ResponseEntity.internalServerError().build();
            }
            case "flaky" -> {
                if (call % 2 == 0) {
                    log.warn("[MOCK] Flaky mode — failing call#{}", call);
                    yield ResponseEntity.internalServerError().build();
                }
                yield ResponseEntity.ok(productOrDefault(id));
            }
            case "slow" -> {
                log.warn("[MOCK] Slow mode — sleeping 4s for call#{}", call);
                Thread.sleep(4_000);
                yield ResponseEntity.ok(productOrDefault(id));
            }
            default -> ResponseEntity.ok(productOrDefault(id));
        };
    }

    @GetMapping("/api/products")
    public ResponseEntity<List<ProductResponse>> getAllProducts() throws InterruptedException {
        int call = callCount.incrementAndGet();
        log.info("[MOCK] GET /api/products — mode={}, call#{}", mode, call);

        return switch (mode) {
            case "failing" -> ResponseEntity.internalServerError().build();
            case "slow" -> {
                Thread.sleep(4_000);
                yield ResponseEntity.ok(List.copyOf(CATALOGUE.values()));
            }
            default -> ResponseEntity.ok(List.copyOf(CATALOGUE.values()));
        };
    }

    // ── Control endpoints (for demo / manual testing) ──────────────────────

    /**
     * Switch the mock's behaviour mode at runtime.
     *
     * POST /mock/downstream/mode?mode=failing → simulate outage
     * POST /mock/downstream/mode?mode=healthy → restore
     * POST /mock/downstream/mode?mode=flaky → 50% failure rate
     * POST /mock/downstream/mode?mode=slow → slow responses (triggers slow-call CB)
     */
    @PostMapping("/mock/downstream/mode")
    public Map<String, String> setMode(@RequestParam String mode) {
        String previous = this.mode;
        this.mode = mode;
        callCount.set(0);
        log.warn("[MOCK] Mode changed: {} → {}", previous, mode);
        return Map.of("previous", previous, "current", mode, "callCount", "reset to 0");
    }

    @GetMapping("/mock/downstream/status")
    public Map<String, Object> status() {
        return Map.of("mode", mode, "totalCalls", callCount.get(), "catalogue", CATALOGUE.size() + " products");
    }

    // ── Helper ──────────────────────────────────────────────────────────────

    private ProductResponse productOrDefault(Long id) {
        return CATALOGUE.getOrDefault(id,
                ProductResponse.builder()
                        .id(id).name("Generic Product #" + id)
                        .category("Misc").price(0.0).fromCache(false)
                        .build());
    }
}
