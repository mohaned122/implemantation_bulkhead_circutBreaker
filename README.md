# Spring Boot 3 + Resilience4j — Circuit Breaker & Bulkhead Guide

## Project Structure

```
resilience4j-demo/
├── pom.xml
└── src/
    ├── main/
    │   ├── java/com/example/resilience/
    │   │   ├── Resilience4jDemoApplication.java     ← Entry point + @EnableFeignClients
    │   │   ├── controller/
    │   │   │   └── ProductController.java            ← REST endpoints + diagnostic
    │   │   ├── service/
    │   │   │   └── ProductService.java               ← @CircuitBreaker + @Bulkhead logic
    │   │   ├── client/
    │   │   │   └── ProductServiceClient.java         ← Feign declarative HTTP client
    │   │   ├── config/
    │   │   │   └── WebClientConfig.java              ← WebClient + timeouts
    │   │   ├── event/
    │   │   │   ├── CircuitBreakerEventLogger.java    ← Structured CB state logs
    │   │   │   └── BulkheadEventLogger.java          ← Bulkhead rejection logs
    │   │   └── dto/
    │   │       └── ProductResponse.java
    │   └── resources/
    │       └── application.yml                       ← ALL R4j configuration
    └── test/
        └── java/com/example/resilience/
            ├── CircuitBreakerIntegrationTest.java    ← CB lifecycle tests (WireMock)
            └── BulkheadIntegrationTest.java          ← Concurrency limit tests
```

---

## Pattern Reference

### When to Use Circuit Breaker vs Bulkhead

```
┌─────────────────────────────────────────────────────────────────────┐
│  PATTERN           │ PROBLEM IT SOLVES          │ MECHANISM          │
├─────────────────────────────────────────────────────────────────────┤
│  Circuit Breaker   │ Downstream is failing?      │ Monitors failure   │
│                    │ Stop hammering it. Let it   │ rate & open a      │
│                    │ recover. Return fallback.   │ "switch" on trips  │
├─────────────────────────────────────────────────────────────────────┤
│  Semaphore BH      │ Too many concurrent sync    │ Counting semaphore │
│                    │ calls to shared resource?   │ (max N permits)    │
│                    │ Shed excess load fast.      │ runs on caller     │
│                    │                             │ thread             │
├─────────────────────────────────────────────────────────────────────┤
│  ThreadPool BH     │ Slow async I/O blocking     │ Bounded executor + │
│                    │ critical threads?           │ queue; isolates    │
│                    │ Isolate to own pool.        │ slow ops           │
└─────────────────────────────────────────────────────────────────────┘

KEY INSIGHT: They are COMPLEMENTARY. Always use CB + Bulkhead together:
  - CB  → protects against FAILURE RATE (50% of calls fail → trip)
  - BH  → protects against CONCURRENCY (>10 simultaneous calls → shed)
```

---

## Circuit Breaker State Machine

```
                   ┌─────────────────────────────────┐
                   │         CLOSED (normal)          │
                   │  Counting calls in sliding       │
                   │  window. Allowing all calls.     │
                   └────────────┬────────────────────┘
                                │
                   failure_rate ≥ threshold (50%)
                   AND calls ≥ minimum-number-of-calls
                                │
                                ▼
                   ┌─────────────────────────────────┐
                   │          OPEN                    │◄──────────────┐
                   │  All calls rejected immediately. │               │
                   │  No HTTP traffic to downstream.  │               │
                   │  Waiting wait-duration (30s).    │  probe fails  │
                   └────────────┬────────────────────┘               │
                                │                                     │
                   wait-duration elapsed                              │
                   (automatic-transition = true)                      │
                                │                                     │
                                ▼                                     │
                   ┌─────────────────────────────────┐               │
                   │         HALF_OPEN                ├───────────────┘
                   │  Allows N probe calls through.   │
                   │  (permitted-calls-in-half-open)  │
                   └────────────┬────────────────────┘
                                │
                   all probe calls succeed
                                │
                                ▼
                   ┌─────────────────────────────────┐
                   │      CLOSED (recovered)          │
                   └──────────────────────────────────┘
```

---

## Annotation Quick Reference

```java
// ── Circuit Breaker ──────────────────────────────────────────────────────────
// name:           must match resilience4j.circuitbreaker.instances.<name>
// fallbackMethod: same class, same return type, + Throwable param

@CircuitBreaker(name = "productService", fallbackMethod = "getProductFallback")
public ProductResponse getProduct(Long id) { ... }

// ── Semaphore Bulkhead (sync) ────────────────────────────────────────────────
// type = SEMAPHORE → runs on caller thread, counts permits
// Good for: REST calls, DB queries, synchronous resource access

@Bulkhead(name = "productServiceSemaphore",
          type = Bulkhead.Type.SEMAPHORE,
          fallbackMethod = "getProductBulkheadFallback")
public ProductResponse getProduct(Long id) { ... }

// ── ThreadPool Bulkhead (async) ──────────────────────────────────────────────
// type = THREADPOOL → submits to bounded executor, returns CompletableFuture
// Good for: batch jobs, async I/O, isolating slow operations

@Bulkhead(name = "productServiceThreadPool",
          type = Bulkhead.Type.THREADPOOL,
          fallbackMethod = "getAllProductsThreadPoolFallback")
public CompletableFuture<List<ProductResponse>> getAllProductsAsync() { ... }

// ── Combining both (order matters!) ─────────────────────────────────────────
// Execution order: CircuitBreaker → Bulkhead → actual method
// CB is checked FIRST: if OPEN, Bulkhead is never consulted

@CircuitBreaker(name = "productService", fallbackMethod = "fallbackCB")
@Bulkhead(name = "productServiceSemaphore", type = SEMAPHORE, fallbackMethod = "fallbackBH")
public ProductResponse getProduct(Long id) { ... }
```

---

## Fallback Method Rules

```java
// RULE 1: Same return type as protected method
// RULE 2: Same params as protected method + ONE Throwable (or subtype) at the end
// RULE 3: Must be in the SAME CLASS (Spring AOP proxy limitation)
// RULE 4: Can overload by exception type — R4j picks the most specific match

// Most specific — handles only OPEN circuit
private ProductResponse getProductFallback(Long id, CallNotPermittedException ex) { ... }

// Handles BulkheadFullException specifically
private ProductResponse getProductFallback(Long id, BulkheadFullException ex) { ... }

// Generic catch-all — handles any other exception
private ProductResponse getProductFallback(Long id, Exception ex) { ... }
```

---

## Actuator Endpoints

```bash
# All circuit breaker states
GET /actuator/circuitbreakers

# Event history (state transitions, call results)
GET /actuator/circuitbreakerevents

# Semaphore bulkhead state
GET /actuator/bulkheads

# Thread-pool bulkhead metrics
GET /actuator/metrics

# Health (includes CB state — useful for K8s readiness probes)
GET /actuator/health

# Prometheus metrics (scrape these into Grafana)
GET /actuator/prometheus

# CB-specific metrics via Micrometer
GET /actuator/metrics/resilience4j.circuitbreaker.calls
GET /actuator/metrics/resilience4j.circuitbreaker.state
GET /actuator/metrics/resilience4j.bulkhead.available.concurrent.calls
GET /actuator/metrics/resilience4j.bulkhead.thread.pool.size
GET /actuator/metrics/resilience4j.bulkhead.core.thread.pool.size
GET /actuator/metrics/resilience4j.bulkhead.queue.capacity

# Custom diagnostic endpoint (this demo)
GET /api/circuit-breaker/status

# Force state transitions (demo only — remove in production!)
POST /api/circuit-breaker/productService/state?target=OPEN
POST /api/circuit-breaker/productService/state?target=CLOSED
POST /api/circuit-breaker/productService/state?target=HALF_OPEN
```

---

## Simulating Failures (Demo Walkthrough)

```bash
# 1. Start a fake downstream that always fails
#    (use WireMock, or just shut down the downstream)

# 2. Fire requests until CB opens
for i in {1..15}; do
  curl -s http://localhost:8080/api/products/1 | jq '{fromCache,degradedReason}'
done

# 3. Check CB state
curl -s http://localhost:8080/api/circuit-breaker/status | jq .

# Expected output when OPEN:
# {
#   "productService": {
#     "state": "OPEN",
#     "failureRate": "60.0%",
#     "notPermittedCalls": 5,
#     ...
#   }
# }

# 4. Wait 30s (wait-duration-in-open-state)
#    OR force HALF_OPEN manually:
curl -s -X POST "http://localhost:8080/api/circuit-breaker/productService/state?target=HALF_OPEN"

# 5. Restore downstream, fire probe calls
for i in {1..3}; do
  curl -s http://localhost:8080/api/products/1 | jq .
done

# 6. CB should now be CLOSED again
curl -s http://localhost:8080/api/circuit-breaker/status | jq .productService.state
```

---

## Production Tuning Cheat Sheet

### Circuit Breaker

| Parameter                        | Conservative | Balanced | Aggressive |
|----------------------------------|-------------|---------|------------|
| `sliding-window-size`            | 50          | 10      | 5          |
| `minimum-number-of-calls`        | 20          | 5       | 3          |
| `failure-rate-threshold`         | 70%         | 50%     | 30%        |
| `wait-duration-in-open-state`    | 60s         | 30s     | 10s        |
| `permitted-calls-in-half-open`   | 5           | 3       | 1          |

### Semaphore Bulkhead

```
max-concurrent-calls = downstream_throughput(rps) × p99_latency(s)

Example:
  Downstream handles 50 rps at p99 = 200ms
  max-concurrent-calls = 50 × 0.2 = 10 permits

Rule of thumb: set slightly BELOW downstream's actual capacity
               to provide backpressure before it saturates.
```

### ThreadPool Bulkhead

```
core-thread-pool-size  = baseline_async_concurrency
max-thread-pool-size   = peak_async_concurrency (use sparingly)
queue-capacity         = burst_buffer (max acceptable queued tasks)

Total threads = max-thread-pool-size × number_of_instances
             ← must fit within JVM thread budget

For Tomcat (default 200 threads):
  Reserve 150 for HTTP requests
  Use ≤ 50 total across all thread-pool bulkheads
```

---

## Key Dependencies Explained

| Dependency                          | Why It's Needed                                          |
|-------------------------------------|----------------------------------------------------------|
| `resilience4j-spring-boot3`         | Auto-wires R4j registries from `application.yml`; enables annotations |
| `spring-boot-starter-aop`           | **Required** — annotations work via Spring AOP proxies   |
| `spring-boot-starter-actuator`      | Exposes `/actuator/circuitbreakers`, `/health`, etc.     |
| `resilience4j-micrometer`           | Bridges R4j metrics to Micrometer → Prometheus/Grafana   |
| `micrometer-registry-prometheus`    | Optional — enables `/actuator/prometheus` scrape endpoint |
| `spring-cloud-starter-openfeign`    | Declarative REST client; pairs naturally with CB         |
| `spring-boot-starter-webflux`       | Provides `WebClient` for reactive/async HTTP calls       |
| `wiremock-standalone`               | Simulates downstream failures in integration tests       |

---

## Common Pitfalls

1. **Missing `spring-boot-starter-aop`**
   Annotations work silently with no protection. Always verify with
   `/actuator/circuitbreakers` on startup.

2. **Self-invocation doesn't work**
   `serviceA.callB()` → `callB()` — CB on `callB` is NOT applied if both
   are in the same Spring bean. Inject the service through another bean, or use
   `ApplicationContext.getBean()` to get the proxied instance.

3. **Wrong fallback signature**
   The fallback method must accept ALL original parameters + one `Throwable`.
   A mismatch causes a silent no-op (no fallback, exception propagates).

4. **Bulkhead applied to async method returning void**
   `@Bulkhead(type=THREADPOOL)` requires `CompletableFuture<T>` return type.
   If the method returns `void` or `T` directly, use `SEMAPHORE` instead.

5. **Not tuning timeouts**
   Without Feign/WebClient timeouts, a slow downstream holds a permit
   indefinitely. Always pair bulkheads with connection + read timeouts.
