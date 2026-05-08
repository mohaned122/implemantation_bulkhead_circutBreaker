package com.example.resilience.event;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.circuitbreaker.event.CircuitBreakerOnStateTransitionEvent;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Listens to ALL circuit breakers registered in the R4j registry and emits
 * structured log lines whenever the state machine transitions.
 *
 * ┌───────────────────────────────────────────────────────────┐
 * │  CLOSED  ──(failure rate ≥ threshold)──▶  OPEN            │
 * │  OPEN    ──(waitDurationInOpenState elapsed)──▶ HALF_OPEN  │
 * │  HALF_OPEN ──(probe calls pass)──▶  CLOSED                 │
 * │  HALF_OPEN ──(probe calls fail)──▶  OPEN                   │
 * └───────────────────────────────────────────────────────────┘
 *
 * These log lines are invaluable for debugging in production because they give
 * exact timestamps for every state change — no need to poll /actuator/health.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CircuitBreakerEventLogger {

    private final CircuitBreakerRegistry circuitBreakerRegistry;

    @PostConstruct
    public void registerEventListeners() {
        // Register listeners on all existing CBs, and on any future ones created dynamically.
        circuitBreakerRegistry.getAllCircuitBreakers()
                .forEach(this::attachListeners);

        circuitBreakerRegistry.getEventPublisher()
                .onEntryAdded(event -> attachListeners(event.getAddedEntry()));
    }

    private void attachListeners(CircuitBreaker cb) {
        String name = cb.getName();

        // ── State transitions (most important) ─────────────────────────────
        cb.getEventPublisher()
                .onStateTransition(this::logStateTransition);

        // ── Individual call outcomes ────────────────────────────────────────
        cb.getEventPublisher()
                .onSuccess(e -> log.debug("[CB:{}] ✔ Call succeeded (duration={}ms)",
                        name, e.getElapsedDuration().toMillis()));

        cb.getEventPublisher()
                .onError(e -> log.warn("[CB:{}] ✘ Call failed after {}ms — cause: {}",
                        name, e.getElapsedDuration().toMillis(),
                        e.getThrowable().getClass().getSimpleName()));

        cb.getEventPublisher()
                .onCallNotPermitted(e -> log.warn(
                        "[CB:{}] ⛔ Call REJECTED — circuit is OPEN", name));

        // ── Slow calls (counted toward failure rate if configured) ──────────
        cb.getEventPublisher()
                .onSlowCallRateExceeded(e -> log.warn(
                        "[CB:{}] 🐢 Slow call rate threshold exceeded: {}%",
                        name, e.getSlowCallRate()));

        // ── Failure rate ────────────────────────────────────────────────────
        cb.getEventPublisher()
                .onFailureRateExceeded(e -> log.warn(
                        "[CB:{}] 🚨 Failure rate threshold exceeded: {}%",
                        name, e.getFailureRate()));
    }

    private void logStateTransition(CircuitBreakerOnStateTransitionEvent event) {
        log.warn(
                "╔═══════════════════════════════════════════╗\n" +
                "  Circuit Breaker [{}] STATE CHANGE\n" +
                "  {} → {}\n" +
                "╚═══════════════════════════════════════════╝",
                event.getCircuitBreakerName(),
                event.getStateTransition().getFromState(),
                event.getStateTransition().getToState()
        );
    }
}
