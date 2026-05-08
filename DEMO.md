# Resilience4j Demo Guide

## 1. Run the Project

### Prerequisites

- Java 21+
- Maven 3.9+

### Start the application

```bash
mvn clean spring-boot:run
```

Application base URL:

- `http://localhost:8080`

Health and diagnostics:

- `GET /actuator/health`
- `GET /api/circuit-breaker/status`
- `GET /actuator/circuitbreakers`
- `GET /actuator/bulkheads`
- `GET /actuator/metrics` (thread pool bulkhead metrics: `resilience4j.bulkhead.thread.pool.size`, etc.)

## 2. Basic Functional Check

```bash
curl -i http://localhost:8080/api/products/1
curl -i http://localhost:8080/api/products
curl -i http://localhost:8080/api/products/1/reactive
```

Expected result (healthy downstream):

- HTTP `200`
- `fromCache=false`

## 3. Trigger Circuit Breaker

The embedded mock downstream is mounted under `/mock-api` to avoid route conflicts.

### 3.1 Force downstream failures

```bash
Invoke-WebRequest -Method POST "http://localhost:8080/mock-api/mock/downstream/mode?mode=failing"
```

### 3.2 Generate failing traffic

```bash
1..30 | ForEach-Object {
    Start-Job {
        curl.exe -s http://localhost:8080/api/products/1
    }
}
```

### 3.3 Check circuit state

```bash
curl -s http://localhost:8080/api/circuit-breaker/status
```

Expected behavior:

- Circuit `productService` transitions `CLOSED -> OPEN`
- Responses become degraded fallback responses (HTTP `206` from controller)
- Payload fields include:
  - `fromCache=true`
  - `degradedReason` with circuit/busy information

### 3.4 Recovery path

```bash
Invoke-WebRequest -Method POST "http://localhost:8080/mock-api/mock/downstream/mode?mode=healthy"
# Wait for open wait-duration to elapse (configured 30s), or force state for demo:
Invoke-WebRequest -Method POST "http://localhost:8080/api/circuit-breaker/productService/state?target=HALF_OPEN"
```

Expected behavior:

- On successful probe calls, circuit transitions `HALF_OPEN -> CLOSED`
- Responses return to normal (`200`, `fromCache=false`)

## 4. Test Bulkhead Isolation

### 4.1 Simulate slow downstream

```bash
Invoke-WebRequest -Method POST "http://localhost:8080/mock-api/mock/downstream/mode?mode=slow"
```

### 4.2 Stress semaphore bulkhead endpoint

```bash
# Example using Apache Bench (20 concurrent requests)
ab -n 40 -c 20 http://127.0.0.1:8080/api/products/1
1..40 | ForEach-Object {
    Start-Job {
        curl.exe -s http://127.0.0.1:8080/api/products/1
    }
}
```

Expected behavior:

- Semaphore bulkhead (`productServiceSemaphore`) limits concurrent calls
- Some requests receive degraded fallback (HTTP `206`)
- Logs show bulkhead rejection events

### 4.3 Stress thread-pool bulkhead endpoint

```bash
ab -n 60 -c 30 http://127.0.0.1:8080/api/products
1..60 | ForEach-Object {
    Start-Job {
        curl.exe -s http://127.0.0.1:8080/api/products
    }
}
```

Expected behavior:

- Thread-pool bulkhead (`productServiceThreadPool`) protects server threads
- Overflow requests are rejected and returned as fallback responses
- Logs show thread-pool bulkhead rejection events

## 5. Expected Outputs Summary

### Circuit Breaker Open (example)

```json
{
  "id": 1,
  "name": "Cached Product #1",
  "category": "UNKNOWN",
  "price": 0.0,
  "fromCache": true,
  "degradedReason": "Circuit breaker OPEN — downstream unavailable"
}
```

### Diagnostic endpoint snapshot (example)

```json
{
  "productService": {
    "state": "OPEN",
    "failureRate": "100.0%",
    "bufferedCalls": 10,
    "failedCalls": 10,
    "successfulCalls": 0,
    "notPermittedCalls": 5
  }
}
```

## 6. Automated Verification

Run all integration tests:

```bash
mvn test
```

What is covered:

- Circuit breaker lifecycle (`CLOSED`, `OPEN`, `HALF_OPEN`, recovery)
- Semaphore bulkhead load shedding
- Thread-pool bulkhead isolation and overflow rejection
