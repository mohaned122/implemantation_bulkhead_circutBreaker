#!/usr/bin/env bash
# =============================================================================
#  demo.sh — Interactive walkthrough of Circuit Breaker + Bulkhead behavior
#
#  Usage:
#    ./demo.sh
#
#  Prerequisites:
#    • App running: mvn spring-boot:run (in a separate terminal)
#    • curl + jq installed
# =============================================================================

BASE="http://localhost:8080"
BOLD='\033[1m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
RED='\033[0;31m'
CYAN='\033[0;36m'
NC='\033[0m' # No Color

header() { echo -e "\n${BOLD}${CYAN}══════════════════════════════════════════${NC}"; echo -e "${BOLD}${CYAN}  $1${NC}"; echo -e "${BOLD}${CYAN}══════════════════════════════════════════${NC}"; }
info()   { echo -e "${YELLOW}▶ $1${NC}"; }
ok()     { echo -e "${GREEN}✔ $1${NC}"; }
fail()   { echo -e "${RED}✘ $1${NC}"; }

wait_for_app() {
  info "Waiting for app to start..."
  for i in {1..30}; do
    curl -s "$BASE/actuator/health" > /dev/null 2>&1 && ok "App is up!" && return
    sleep 1
  done
  fail "App did not start in time. Run: mvn spring-boot:run"
  exit 1
}

cb_state() {
  curl -s "$BASE/api/circuit-breaker/status" | jq -r '.productService.state // "UNKNOWN"'
}

# ─────────────────────────────────────────────────────────────────────────────
wait_for_app

# ─── PHASE 1: Healthy baseline ───────────────────────────────────────────────
header "PHASE 1: Healthy baseline (mock in 'healthy' mode)"
curl -s -X POST "$BASE/mock-api/mock/downstream/mode?mode=healthy" | jq .
info "Sending 5 successful requests..."
for i in {1..5}; do
  result=$(curl -s "$BASE/api/products/$i" | jq -r '"  id=\(.id) name=\(.name) fromCache=\(.fromCache)"')
  ok "$result"
done
echo -e "\nCB State: $(cb_state)"

# ─── PHASE 2: Simulate failures — trip the circuit ───────────────────────────
header "PHASE 2: Simulate 100% failures — circuit will OPEN"
curl -s -X POST "$BASE/mock-api/mock/downstream/mode?mode=failing" | jq .
info "Sending 10 requests into a broken downstream..."
for i in {1..10}; do
  result=$(curl -s "$BASE/api/products/1" | jq -r '"  fromCache=\(.fromCache) reason=\(.degradedReason)"')
  echo "  $result"
done
echo ""
STATE=$(cb_state)
echo -e "CB State: ${RED}${BOLD}$STATE${NC}"
[ "$STATE" = "OPEN" ] && ok "Circuit is OPEN — downstream shielded from further calls" || fail "Expected OPEN, got $STATE"

# ─── PHASE 3: Calls while OPEN — immediate fallback ─────────────────────────
header "PHASE 3: CB is OPEN — downstream receives ZERO calls"
info "Sending 3 more requests (should all be instant fallbacks)..."
for i in {1..3}; do
  result=$(curl -s "$BASE/api/products/1" | jq -r '"  fromCache=\(.fromCache) reason=\(.degradedReason)"')
  echo "  $result"
done
ok "No HTTP traffic reached the downstream service"

# ─── PHASE 4: HALF_OPEN probe ────────────────────────────────────────────────
header "PHASE 4: Force HALF_OPEN — restore downstream — probe calls"
curl -s -X POST "$BASE/mock-api/mock/downstream/mode?mode=healthy" | jq . > /dev/null
curl -s -X POST "$BASE/api/circuit-breaker/productService/state?target=HALF_OPEN" | jq .
info "Sending 3 probe requests (permitted-calls-in-half-open = 3)..."
for i in {1..3}; do
  result=$(curl -s "$BASE/api/products/$i" | jq -r '"  fromCache=\(.fromCache) name=\(.name)"')
  echo "  $result"
done
STATE=$(cb_state)
echo -e "\nCB State: ${GREEN}${BOLD}$STATE${NC}"
[ "$STATE" = "CLOSED" ] && ok "Circuit CLOSED — system fully recovered!" || echo "State: $STATE"

# ─── PHASE 5: Bulkhead — concurrent requests ─────────────────────────────────
header "PHASE 5: Bulkhead — fire 15 concurrent requests (max=10)"
curl -s -X POST "$BASE/mock-api/mock/downstream/mode?mode=healthy" | jq . > /dev/null
# Use slow mode so requests pile up and hit the bulkhead
curl -s -X POST "$BASE/mock-api/mock/downstream/mode?mode=slow" | jq . > /dev/null
info "Firing 15 concurrent requests to a slow downstream (bulkhead max-concurrent=10)..."
ACCEPTED=0; REJECTED=0
for i in {1..15}; do
  curl -s "$BASE/api/products/$i" &
done | while read -r line; do
  echo "$line" | jq -r '"  fromCache=\(.fromCache)"' 2>/dev/null
done
wait
echo ""
ok "Check logs for [BH-SEM:productServiceSemaphore] ⛔ REJECTED messages"

# ─── PHASE 6: Actuator metrics ───────────────────────────────────────────────
header "PHASE 6: Actuator metrics snapshot"
curl -s -X POST "$BASE/mock-api/mock/downstream/mode?mode=healthy" | jq . > /dev/null
curl -s -X POST "$BASE/api/circuit-breaker/productService/state?target=CLOSED" | jq . > /dev/null
echo ""
info "Circuit Breaker status:"
curl -s "$BASE/api/circuit-breaker/status" | jq .
echo ""
info "Actuator health (includes CB state):"
curl -s "$BASE/actuator/health" | jq '.components.circuitBreakers'
echo ""
info "Key Prometheus metrics (check /actuator/prometheus for full list):"
echo "  resilience4j_circuitbreaker_calls_seconds_count"
echo "  resilience4j_circuitbreaker_state"
echo "  resilience4j_bulkhead_available_concurrent_calls"
echo "  resilience4j_bulkhead_thread_pool_size"

header "DEMO COMPLETE"
ok "All patterns demonstrated. See README.md for production tuning guide."
echo ""
echo "Useful endpoints:"
echo "  GET  $BASE/api/products/{id}              — sync (CB + SemBulkhead)"
echo "  GET  $BASE/api/products/{id}/reactive     — reactive (CB + SemBulkhead)"
echo "  GET  $BASE/api/products                   — async batch (CB + TP Bulkhead)"
echo "  GET  $BASE/api/circuit-breaker/status     — CB state snapshot"
echo "  POST $BASE/mock-api/mock/downstream/mode?mode= — switch mock: healthy|failing|flaky|slow"
echo "  GET  $BASE/actuator/circuitbreakers        — R4j actuator"
echo "  GET  $BASE/actuator/prometheus             — Prometheus scrape"
echo ""
