package com.example.resilience.event;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.bulkhead.ThreadPoolBulkhead;
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Logs Semaphore-Bulkhead and ThreadPool-Bulkhead events.
 *
 * SEMAPHORE BULKHEAD
 *   Limits concurrent synchronous calls by counting "permits".
 *   When all permits are taken, new calls throw BulkheadFullException.
 *   Best for: rate-limiting a shared resource (DB pool, partner API, etc.)
 *
 * THREAD-POOL BULKHEAD
 *   Submits calls to a bounded executor. Overflow goes to a bounded queue;
 *   when queue is also full, a BulkheadFullException is thrown.
 *   Best for: isolating slow I/O from critical paths so one slow downstream
 *   cannot exhaust the main Tomcat thread pool.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BulkheadEventLogger {

    private final BulkheadRegistry           semaphoreBulkheadRegistry;
    private final ThreadPoolBulkheadRegistry  threadPoolBulkheadRegistry;

    @PostConstruct
    public void registerListeners() {

        // ── Semaphore bulkheads ─────────────────────────────────────────────
        semaphoreBulkheadRegistry.getAllBulkheads()
                .forEach(this::attachSemaphoreListeners);
        semaphoreBulkheadRegistry.getEventPublisher()
                .onEntryAdded(e -> attachSemaphoreListeners(e.getAddedEntry()));

        // ── ThreadPool bulkheads ────────────────────────────────────────────
        threadPoolBulkheadRegistry.getAllBulkheads()
                .forEach(this::attachThreadPoolListeners);
        threadPoolBulkheadRegistry.getEventPublisher()
                .onEntryAdded(e -> attachThreadPoolListeners(e.getAddedEntry()));
    }

    private void attachSemaphoreListeners(Bulkhead bh) {
        bh.getEventPublisher()
                .onCallPermitted(e  -> log.debug("[BH-SEM:{}] ✔ Permit granted", bh.getName()))
                .onCallRejected(e   -> log.warn( "[BH-SEM:{}] ⛔ REJECTED — max concurrent calls reached", bh.getName()))
                .onCallFinished(e   -> log.debug("[BH-SEM:{}] ↩ Permit released", bh.getName()));
    }

    private void attachThreadPoolListeners(ThreadPoolBulkhead bh) {
        bh.getEventPublisher()
                .onCallPermitted(e  -> log.debug("[BH-TP:{}] ✔ Task submitted to pool", bh.getName()))
                .onCallRejected(e   -> log.warn( "[BH-TP:{}] ⛔ REJECTED — pool + queue full", bh.getName()))
                .onCallFinished(e   -> log.debug("[BH-TP:{}] ↩ Task completed", bh.getName()));
    }
}
