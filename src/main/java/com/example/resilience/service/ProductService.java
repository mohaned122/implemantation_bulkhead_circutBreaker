package com.example.resilience.service;

import com.example.resilience.client.ProductServiceClient;
import com.example.resilience.dto.ProductResponse;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * ProductService — the core of the fault-tolerance demo.
 *
 * ┌──────────────────────────────────────────────────────────────────┐
 * │  Pattern              │ Annotation       │ When it applies        │
 * ├──────────────────────────────────────────────────────────────────┤
 * │  Circuit Breaker      │ @CircuitBreaker  │ All remote calls       │
 * │  Semaphore Bulkhead   │ @Bulkhead(SEMAPHORE)│ Sync REST calls     │
 * │  ThreadPool Bulkhead  │ @Bulkhead(THREADPOOL)│ Async/batch calls  │
 * └──────────────────────────────────────────────────────────────────┘
 *
 * WHY BOTH CIRCUIT BREAKER AND BULKHEAD?
 * ──────────────────────────────────────
 * • Circuit Breaker answers: "Is the downstream healthy right now?"
 *   It monitors success/failure rates and OPENS when the downstream is
 *   degraded — stopping the cascade of failures immediately.
 *
 * • Bulkhead answers: "How many requests can hit the downstream at once?"
 *   It limits concurrency so a sudden spike cannot exhaust shared resources
 *   (thread pool, DB connections, downstream capacity).
 *
 * They are complementary: CB protects against failure rates; Bulkhead
 * protects against concurrency overload.  You almost always want both.
 *
 * ANNOTATION ORDERING (important!)
 * ─────────────────────────────────
 * Resilience4j applies patterns in this order (outermost → innermost):
 *   Retry → CircuitBreaker → RateLimiter → TimeLimiter → Bulkhead → Function
 *
 * So the Circuit Breaker checks state BEFORE the Bulkhead acquires a permit.
 * If CB is OPEN, the call is rejected immediately without consuming a bulkhead slot.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductService {

    private final ProductServiceClient productServiceClient;  // Feign (sync)
    private final WebClient             productServiceWebClient; // WebClient (async)

    // ═══════════════════════════════════════════════════════════════════════
    //  1. GET SINGLE PRODUCT — Semaphore Bulkhead + Circuit Breaker
    //
    //  Semaphore bulkhead is the right choice for synchronous calls because:
    //  • It runs on the CALLER's thread (no context-switching overhead)
    //  • It counts concurrent executions, not queue depth
    //  • Rejected calls fail-fast before wasting thread time
    // ═══════════════════════════════════════════════════════════════════════
    @CircuitBreaker(name = "productService", fallbackMethod = "getProductFallback")
    @Bulkhead(name = "productServiceSemaphore", type = Bulkhead.Type.SEMAPHORE,
              fallbackMethod = "getProductBulkheadFallback")
    public ProductResponse getProduct(Long id) {
        log.info("Fetching product [id={}] from downstream via Feign", id);
        return productServiceClient.getProduct(id);
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  2. GET ALL PRODUCTS — ThreadPool Bulkhead + Circuit Breaker
    //
    //  ThreadPool bulkhead is the right choice for async/batch operations:
    //  • Submission happens on the CALLER's thread, execution on the pool
    //  • Isolates slow bulk operations from the main Tomcat thread pool
    //  • If the pool is full, queued tasks wait; if queue is full → rejected
    //  • Returns CompletableFuture<T> — caller can join or compose
    // ═══════════════════════════════════════════════════════════════════════
    @CircuitBreaker(name = "productService", fallbackMethod = "getAllProductsFallback")
    @Bulkhead(name = "productServiceThreadPool", type = Bulkhead.Type.THREADPOOL,
              fallbackMethod = "getAllProductsThreadPoolFallback")
    public CompletableFuture<List<ProductResponse>> getAllProductsAsync() {
        log.info("Fetching ALL products from downstream via Feign (async/thread-pool)");
        // CompletableFuture.supplyAsync is wrapped by the ThreadPool bulkhead executor
        return CompletableFuture.supplyAsync(() -> productServiceClient.getAllProducts());
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  3. GET PRODUCT via WebClient — Semaphore Bulkhead + Circuit Breaker
    //
    //  Uses WebClient (reactive) instead of Feign. The Semaphore bulkhead
    //  limits how many concurrent reactive pipelines can be assembled.
    //  For full reactive protection, pair with R4j's ReactorResilienceDecorators.
    // ═══════════════════════════════════════════════════════════════════════
    @CircuitBreaker(name = "productServiceWebClient", fallbackMethod = "getProductWebClientFallback")
    @Bulkhead(name = "productServiceSemaphore", type = Bulkhead.Type.SEMAPHORE,
              fallbackMethod = "getProductWebClientBulkheadFallback")
    public Mono<ProductResponse> getProductReactive(Long id) {
        log.info("Fetching product [id={}] from downstream via WebClient (reactive)", id);
        return productServiceWebClient.get()
                .uri("/api/products/{id}", id)
                .retrieve()
                .bodyToMono(ProductResponse.class)
                .doOnError(e -> log.error("WebClient call failed for product [id={}]: {}", id, e.getMessage()));
    }


    // ═══════════════════════════════════════════════════════════════════════
    //  FALLBACK METHODS
    //
    //  Rules:
    //  • Method signature must match protected method PLUS a Throwable parameter
    //  • Return type must be identical
    //  • Must be in the SAME class (Spring AOP limitation — same proxy)
    //  • Declared private/package-private is fine; they are called reflectively
    // ═══════════════════════════════════════════════════════════════════════

    /** CircuitBreaker fallback — downstream is OPEN or erroring */
    private ProductResponse getProductFallback(Long id, CallNotPermittedException ex) {
        log.warn("Circuit OPEN for productService — returning cached fallback for product [id={}]", id);
        return buildFallback(id, "Circuit breaker OPEN — downstream unavailable");
    }

    /** CircuitBreaker fallback — generic exception (5xx, timeout, etc.) */
    private ProductResponse getProductFallback(Long id, Exception ex) {
        log.warn("productService call failed for [id={}] — {}", id, ex.getMessage());
        return buildFallback(id, "Downstream error — cached fallback returned");
    }

    /** Semaphore Bulkhead fallback — too many concurrent callers */
    private ProductResponse getProductBulkheadFallback(Long id, BulkheadFullException ex) {
        log.warn("Bulkhead full for productServiceSemaphore — shedding request for [id={}]", id);
        return buildFallback(id, "Service busy — try again shortly (bulkhead full)");
    }

    /** Semaphore Bulkhead fallback — generic */
    private ProductResponse getProductBulkheadFallback(Long id, Exception ex) {
        return buildFallback(id, "Request load-shedded — " + ex.getMessage());
    }

    /** ThreadPool Bulkhead fallback — pool + queue are full */
    private CompletableFuture<List<ProductResponse>> getAllProductsThreadPoolFallback(BulkheadFullException ex) {
        log.warn("ThreadPool bulkhead full — rejecting getAllProducts batch request");
        return CompletableFuture.completedFuture(List.of(
                buildFallback(0L, "Batch request rejected — server busy (thread-pool bulkhead full)")
        ));
    }

    /** CircuitBreaker fallback for getAllProducts */
    private CompletableFuture<List<ProductResponse>> getAllProductsFallback(Exception ex) {
        log.warn("Circuit breaker fallback for getAllProducts: {}", ex.getMessage());
        return CompletableFuture.completedFuture(List.of(
                buildFallback(0L, "Circuit OPEN — returning empty product list")
        ));
    }

    /** WebClient CircuitBreaker fallback */
    private Mono<ProductResponse> getProductWebClientFallback(Long id, Exception ex) {
        log.warn("WebClient circuit breaker fallback for [id={}]: {}", id, ex.getMessage());
        return Mono.just(buildFallback(id, "Circuit OPEN — reactive fallback returned"));
    }

    /** WebClient Bulkhead fallback */
    private Mono<ProductResponse> getProductWebClientBulkheadFallback(Long id, BulkheadFullException ex) {
        log.warn("WebClient bulkhead fallback for [id={}]", id);
        return Mono.just(buildFallback(id, "Too many concurrent reactive calls — bulkhead full"));
    }

    // ─── helpers ────────────────────────────────────────────────────────────

    private ProductResponse buildFallback(Long id, String reason) {
        return ProductResponse.builder()
                .id(id)
                .name("Cached Product #" + id)
                .category("UNKNOWN")
                .price(0.0)
                .fromCache(true)
                .degradedReason(reason)
                .build();
    }
}
