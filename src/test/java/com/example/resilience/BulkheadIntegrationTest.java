package com.example.resilience;

import com.example.resilience.dto.ProductResponse;
import com.example.resilience.service.ProductService;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test — Bulkhead concurrency limits.
 *
 * Test 1: Semaphore bulkhead — max-concurrent-calls=10.
 *   Send 20 concurrent requests; at least 10 should be rejected (fromCache=true).
 *
 * Test 2: ThreadPool bulkhead — pool=3, queue=15, max=7.
 *   Flood with 30 async tasks; tasks beyond pool+queue should be rejected.
 *
 * Design note: these tests use a WireMock "delay" to hold connections open
 * while we concurrently fire requests. Without the delay, calls complete so
 * fast that the bulkhead never actually fills up.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BulkheadIntegrationTest {

    static WireMockServer wireMock;

    @Autowired ProductService            productService;
    @Autowired BulkheadRegistry          semaphoreBulkheadRegistry;
    @Autowired ThreadPoolBulkheadRegistry threadPoolBulkheadRegistry;

    @BeforeAll
    static void startWireMock() {
        wireMock = new WireMockServer(WireMockConfiguration.options().port(9091));
        wireMock.start();
        WireMock.configureFor("localhost", 9091);
    }

    @AfterAll
    static void stopWireMock() {
        wireMock.stop();
    }

    @BeforeEach
    void resetWireMock() {
        wireMock.resetAll();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("clients.product-service.url", () -> "http://localhost:9091");
    }

    // ── Test 1: Semaphore Bulkhead rejects excess concurrent calls ──────────

    @Test
    @Order(1)
    void semaphoreBulkhead_rejectsExcessConcurrentCalls() throws InterruptedException {
        // Arrange: slow downstream (1 second per call) — forces concurrency
        stubFor(get(urlPathMatching("/api/products/[0-9]+"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                            {"id":1,"name":"Slow Product","category":"Test",
                             "price":1.0,"fromCache":false}
                            """)
                        .withFixedDelay(1_000)));   // 1 second simulated latency

        int totalRequests = 20;   // config: max-concurrent-calls = 10
        int expectedRejections = 10; // 20 - 10 = 10 should be rejected

        AtomicInteger accepted  = new AtomicInteger(0);
        AtomicInteger rejected  = new AtomicInteger(0);
        List<Future<ProductResponse>> futures = new ArrayList<>();

        ExecutorService executor = Executors.newFixedThreadPool(totalRequests);
        CountDownLatch startGate = new CountDownLatch(1);

        // Submit all 20 requests to fire simultaneously
        for (int i = 0; i < totalRequests; i++) {
            long id = i;
            futures.add(executor.submit(() -> {
                startGate.await();   // all threads wait here, then fire together
                return productService.getProduct(id);
            }));
        }

        startGate.countDown();  // release all threads at once

        for (Future<ProductResponse> f : futures) {
            try {
                ProductResponse response = f.get(3, TimeUnit.SECONDS);
                if (response.fromCache()) {
                    rejected.incrementAndGet();
                } else {
                    accepted.incrementAndGet();
                }
            } catch (ExecutionException | TimeoutException e) {
                rejected.incrementAndGet();
            }
        }

        executor.shutdown();

        System.out.printf("Semaphore BH: accepted=%d, rejected=%d (total=%d)%n",
                accepted.get(), rejected.get(), totalRequests);

        // Assert: we got some rejections (exact count depends on timing)
        assertThat(rejected.get()).isGreaterThanOrEqualTo(expectedRejections);
        assertThat(accepted.get()).isLessThanOrEqualTo(10);
    }

    // ── Test 2: ThreadPool Bulkhead rejects tasks beyond pool+queue capacity ─

    @Test
    @Order(2)
    void threadPoolBulkhead_rejectsTasksBeyondCapacity() throws InterruptedException {
        // Arrange: slow downstream — forces thread pool saturation
        stubFor(get(urlEqualTo("/api/products"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("[]")
                        .withFixedDelay(500)));

        // config: core=3, max=7, queue=15  → capacity=7+15=22
        int totalRequests = 30;  // 30 > 22, so 8 should be rejected

        AtomicInteger accepted  = new AtomicInteger(0);
        AtomicInteger rejected  = new AtomicInteger(0);
        List<CompletableFuture<Void>> futures = new ArrayList<>();

        for (int i = 0; i < totalRequests; i++) {
            CompletableFuture<Void> f = productService.getAllProductsAsync()
                    .thenAccept(products -> {
                        boolean isRejected = products.stream().anyMatch(ProductResponse::fromCache);
                        if (isRejected) rejected.incrementAndGet();
                        else            accepted.incrementAndGet();
                    })
                    .exceptionally(ex -> {
                        rejected.incrementAndGet();
                        return null;
                    });
            futures.add(f);
        }

        // Wait for all to complete
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .orTimeout(10, TimeUnit.SECONDS)
                .join();

        System.out.printf("ThreadPool BH: accepted=%d, rejected=%d (total=%d)%n",
                accepted.get(), rejected.get(), totalRequests);

        assertThat(rejected.get()).isGreaterThan(0);
        System.out.println("✅ ThreadPool bulkhead correctly rejected overflow tasks");
    }
}
