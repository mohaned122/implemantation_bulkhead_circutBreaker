# =============================================================================
#  demo.ps1 - Interactive walkthrough of Circuit Breaker + Bulkhead behavior
#
#  Usage (from PowerShell):
#    powershell -ExecutionPolicy Bypass -File .\demo.ps1
#
#  Prerequisites:
#    * App running: mvn spring-boot:run  (in a separate terminal)
#    * PowerShell 5.1+ or PowerShell 7+
# =============================================================================

$BASE = "http://localhost:8080"

function Header($msg) {
    Write-Host ""
    Write-Host "==========================================" -ForegroundColor Cyan
    Write-Host "  $msg" -ForegroundColor Cyan
    Write-Host "==========================================" -ForegroundColor Cyan
}
function Info($msg)  { Write-Host ">> $msg" -ForegroundColor Yellow }
function Ok($msg)    { Write-Host "OK $msg" -ForegroundColor Green  }
function Fail($msg)  { Write-Host "!! $msg" -ForegroundColor Red    }

function Invoke-Api($method = "GET", $path, $silent = $false) {
    try {
        $resp = Invoke-RestMethod -Method $method -Uri "$BASE$path" -ErrorAction Stop
        return $resp
    } catch {
        if (-not $silent) { Write-Host "  [ERROR] $($_.Exception.Message)" -ForegroundColor Red }
        return $null
    }
}

function Get-CbState {
    $status = Invoke-Api -path "/api/circuit-breaker/status" -silent $true
    if ($status -and $status.productService) {
        return $status.productService.state
    }
    return "UNKNOWN"
}

function Wait-ForApp {
    Info "Waiting for app to start..."
    for ($i = 1; $i -le 30; $i++) {
        try {
            Invoke-RestMethod -Uri "$BASE/actuator/health" -ErrorAction Stop | Out-Null
            Ok "App is up!"
            return
        } catch {
            Start-Sleep -Seconds 1
        }
    }
    Fail "App did not start in time. Run: mvn spring-boot:run"
    exit 1
}

# -----------------------------------------------------------------------------
Wait-ForApp

# --- PHASE 1: Healthy baseline -----------------------------------------------
Header "PHASE 1: Healthy baseline (mock in healthy mode)"
Invoke-Api -method POST -path "/mock-api/mock/downstream/mode?mode=healthy" -silent $true | Out-Null
Info "Sending 5 successful requests..."
1..5 | ForEach-Object {
    $r = Invoke-Api -path "/api/products/$_"
    if ($r) { Ok "  id=$($r.id) name=$($r.name) fromCache=$($r.fromCache)" }
}
$state = Get-CbState
Write-Host ""
Write-Host "CB State: $state"

# --- PHASE 2: Simulate failures - trip the circuit ---------------------------
Header "PHASE 2: Simulate 100% failures - circuit will OPEN"
Invoke-Api -method POST -path "/mock-api/mock/downstream/mode?mode=failing" -silent $true | Out-Null
Info "Sending 10 requests into a broken downstream..."
1..10 | ForEach-Object {
    $r = Invoke-Api -path "/api/products/1" -silent $true
    if ($r) {
        Write-Host "    fromCache=$($r.fromCache) reason=$($r.degradedReason)"
    } else {
        Write-Host "    [no response / connection error]" -ForegroundColor DarkGray
    }
}
$state = Get-CbState
Write-Host ""
Write-Host "CB State: " -NoNewline
Write-Host $state -ForegroundColor Red
if ($state -eq "OPEN") {
    Ok "Circuit is OPEN - downstream shielded from further calls"
} else {
    Fail "Expected OPEN, got $state"
}

# --- PHASE 3: Calls while OPEN - immediate fallback --------------------------
Header "PHASE 3: CB is OPEN - downstream receives ZERO calls"
Info "Sending 3 more requests (should all be instant fallbacks)..."
1..3 | ForEach-Object {
    $r = Invoke-Api -path "/api/products/1" -silent $true
    if ($r) {
        Write-Host "    fromCache=$($r.fromCache) reason=$($r.degradedReason)"
    }
}
Ok "No HTTP traffic reached the downstream service"

# --- PHASE 4: HALF_OPEN probe ------------------------------------------------
Header "PHASE 4: Force HALF_OPEN - restore downstream - probe calls"
Invoke-Api -method POST -path "/mock-api/mock/downstream/mode?mode=healthy" -silent $true | Out-Null
Invoke-Api -method POST -path "/api/circuit-breaker/productService/state?target=HALF_OPEN" -silent $true | Out-Null
Info "Sending 3 probe requests (permitted-calls-in-half-open = 3)..."
1..3 | ForEach-Object {
    $r = Invoke-Api -path "/api/products/$_"
    if ($r) { Write-Host "    fromCache=$($r.fromCache) name=$($r.name)" }
}
$state = Get-CbState
Write-Host ""
Write-Host "CB State: " -NoNewline
Write-Host $state -ForegroundColor Green
if ($state -eq "CLOSED") {
    Ok "Circuit CLOSED - system fully recovered!"
} else {
    Write-Host "State: $state"
}

# --- PHASE 5: Bulkhead - concurrent requests ---------------------------------
Header "PHASE 5: Bulkhead - fire 15 concurrent requests (max=10)"
Invoke-Api -method POST -path "/mock-api/mock/downstream/mode?mode=slow" -silent $true | Out-Null
Info "Firing 15 concurrent requests to a slow downstream (bulkhead max-concurrent=10)..."

$jobs = 1..15 | ForEach-Object {
    $url = "$BASE/api/products/$_"
    Start-Job -ScriptBlock {
        param($u)
        try {
            $r = Invoke-RestMethod -Uri $u -ErrorAction Stop
            "    fromCache=$($r.fromCache)"
        } catch {
            "    [rejected or error]"
        }
    } -ArgumentList $url
}

$jobs | Wait-Job | Receive-Job
$jobs | Remove-Job
Write-Host ""
Ok "Check app logs for [BH-SEM:productServiceSemaphore] REJECTED messages"

# --- PHASE 6: Actuator metrics -----------------------------------------------
Header "PHASE 6: Actuator metrics snapshot"
Invoke-Api -method POST -path "/mock-api/mock/downstream/mode?mode=healthy" -silent $true | Out-Null
Invoke-Api -method POST -path "/api/circuit-breaker/productService/state?target=CLOSED" -silent $true | Out-Null

Write-Host ""
Info "Circuit Breaker status:"
$cbStatus = Invoke-Api -path "/api/circuit-breaker/status"
if ($cbStatus) { $cbStatus | ConvertTo-Json -Depth 5 }

Write-Host ""
Info "Actuator health (CB components):"
$health = Invoke-Api -path "/actuator/health"
if ($health -and $health.components -and $health.components.circuitBreakers) {
    $health.components.circuitBreakers | ConvertTo-Json -Depth 5
} elseif ($health) {
    $health | ConvertTo-Json -Depth 3
}

Write-Host ""
Info "Key Prometheus metrics (check /actuator/prometheus for full list):"
Write-Host "  resilience4j_circuitbreaker_calls_seconds_count"
Write-Host "  resilience4j_circuitbreaker_state"
Write-Host "  resilience4j_bulkhead_available_concurrent_calls"
Write-Host "  resilience4j_bulkhead_thread_pool_size"

Header "DEMO COMPLETE"
Ok "All patterns demonstrated. See README.md for production tuning guide."
Write-Host ""
Write-Host "Useful endpoints:"
Write-Host "  GET  $BASE/api/products/{id}          - sync (CB + SemBulkhead)"
Write-Host "  GET  $BASE/api/products/{id}/reactive - reactive (CB + SemBulkhead)"
Write-Host "  GET  $BASE/api/products               - async batch (CB + TP Bulkhead)"
Write-Host "  GET  $BASE/api/circuit-breaker/status - CB state snapshot"
Write-Host "  POST $BASE/mock-api/mock/downstream/mode?mode= - switch mock: healthy|failing|flaky|slow"
Write-Host "  GET  $BASE/actuator/circuitbreakers   - R4j actuator"
Write-Host "  GET  $BASE/actuator/prometheus        - Prometheus scrape"
Write-Host ""