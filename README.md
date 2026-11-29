# Agent GC Demo — The Hidden JVM Tax of AI Agents

> Demo project for **JavaFest 2026**: "GC Pauses, Token Spikes, and Thread Starvation — What Your Java AI Agent Isn't Telling You"

This project deliberately implements two patterns side-by-side so you can watch the failure happen in real time, diagnose it with production-grade tooling, and then apply the fix.

## What This Demonstrates

| | BAD Mode | GOOD Mode |
|---|---|---|
| Conversation history sent to LLM | Unbounded (grows forever with turns) | Bounded (last 6 messages only) |
| Context window per request | O(n²) — grows with number of turns | O(1) — constant regardless of turns |
| Token budget locking | `synchronized` method + 5ms sleep | `AtomicLong` CAS — no locking |
| GC collector | G1GC (`-Xmx512m`) | ZGC Generational (`-Xmx512m`) |
| Expected outcome under 20 VU load | GC cascades → thread starvation → errors | Stable ~600ms latency, zero errors |
| Flamegraph signature | Wide BLOCKED bands, GC thread noise | Thin or absent BLOCKED bands |
| OTel `gen_ai.usage.input_tokens` | Climbing every turn | Constant after warm-up |

---

## Prerequisites

### Java 21
```bash
# SDKMAN (recommended — easy switching)
sdk install java 21.0.4-tem
sdk use java 21.0.4-tem
java -version  # must show 21

# Homebrew (macOS)
brew install openjdk@21
```

ZGC Generational requires Java 21+. G1GC is available since Java 7.

### Maven 3.9+
```bash
# SDKMAN
sdk install maven 3.9.8

# Homebrew
brew install maven

mvn -version
```

### Docker Desktop
Required to run WireMock, Jaeger, Prometheus, and Grafana.

```bash
# macOS
brew install --cask docker

# Linux
sudo apt-get install docker-compose-plugin
```

Start Docker Desktop and verify:
```bash
docker --version
docker compose version
```

### k6 (load testing)
```bash
# macOS
brew install k6

# Linux
sudo gpg --no-default-keyring --keyring /usr/share/keyrings/k6-archive-keyring.gpg \
  --keyserver hkp://keyserver.ubuntu.com:80 --recv-keys C5AD17C747E3415A3642D57D77C6C491D6AC1D69
echo "deb [signed-by=/usr/share/keyrings/k6-archive-keyring.gpg] https://dl.k6.io/deb stable main" \
  | sudo tee /etc/apt/sources.list.d/k6.list
sudo apt-get update && sudo apt-get install k6

k6 version
```

### async-profiler (flamegraphs)
Installed via the included script — no manual download needed:
```bash
./scripts/download-profiler.sh
./profiler/asprof --version
```

**Linux requirement:** async-profiler needs access to `perf_events`:
```bash
sudo sysctl kernel.perf_event_paranoid=1
# Or run profiling scripts with sudo
```

---

## Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│                        Demo Components                           │
│                                                                   │
│  ┌───────────────┐                                               │
│  │  k6 Load Test │                                               │
│  │  20 VUs       │                                               │
│  │  8 turns/sess │                                               │
│  └───────┬───────┘                                               │
│          │ POST /api/{bad|good}/chat                             │
│          ▼                                                        │
│  ┌─────────────────────────────────────────────────────┐        │
│  │        Spring AI Agent Service  :8080               │        │
│  │                                                      │        │
│  │  BadAgentService    ←→  InMemoryChatMemory (full)   │        │
│  │  GoodAgentService   ←→  InMemoryChatMemory (bounded)│        │
│  │                                                      │        │
│  │  ChatClient → MessageChatMemoryAdvisor               │        │
│  │            → ObservationRegistry (Micrometer)        │        │
│  └────────┬──────────────┬──────────────────────────────┘        │
│           │              │                                        │
│           │ POST         │ Metrics                               │
│           │ /v1/chat/    │ /actuator/prometheus                  │
│           │ completions  │                                        │
│           ▼              ▼                                        │
│  ┌──────────────┐  ┌────────────┐                               │
│  │  WireMock    │  │ Prometheus │ ──scrape every 5s             │
│  │  :8089       │  │  :9090     │                               │
│  │  (mocks      │  └─────┬──────┘                               │
│  │  OpenAI API) │        │                                        │
│  └──────────────┘        ▼                                        │
│                    ┌───────────┐                                  │
│  OTLP traces ────▶ │  Jaeger   │     ┌─────────┐               │
│  (HTTP :4318)      │  :16686   │     │ Grafana │               │
│                    └───────────┘     │  :3000  │               │
│                                      └─────────┘               │
│                                          ▲                        │
│                                          │ queries Prometheus     │
│                                          │ links traces → Jaeger  │
└─────────────────────────────────────────────────────────────────┘

Flamegraph toolchain (runs alongside the app):
  async-profiler → ./flamegraphs/*.html (open in browser)
```

---

## Quick Start (5 commands)

```bash
# 1. Start infrastructure (Jaeger, Prometheus, Grafana, WireMock)
docker compose up -d

# 2. Build
mvn clean package -DskipTests

# 3. Make scripts executable (first time only)
chmod +x scripts/*.sh

# 4. Start in BAD mode (in a separate terminal — keep it running)
./scripts/run-bad.sh

# 5. Run load test (in another terminal)
k6 run load-test/agent-load-test.js
```

Open Grafana: http://localhost:3000 (admin/admin)
Open Jaeger: http://localhost:16686

Watch the heap climb, GC pauses spike, and latency degrade — then follow the step-by-step guide below to diagnose and fix it.

---

## Step-by-Step Demo Guide

### Part 1: Trigger the Problem (BAD mode)

#### Setup

```bash
# Terminal 1: Infrastructure
docker compose up -d
docker compose ps  # all services should be healthy

# Terminal 2: Build
mvn clean package -DskipTests

# Terminal 3: App (BAD mode)
./scripts/run-bad.sh
# Wait for "Started AgentDemoApplication" in the log
# Verify: curl http://localhost:8080/actuator/health

# Terminal 4: Load test
k6 run load-test/agent-load-test.js
```

#### What to Watch in Grafana

Open http://localhost:3000 → Dashboard: "Agent GC Demo — JVM Tax of AI Agents"

**Panel: JVM Heap Used**
- 0-30s: Steady climb as conversation history accumulates in each session
- 30-60s: Accelerating climb — Old gen objects cannot be reclaimed (they're all live)
- 60-90s: Heap at 85-90% of 512m → G1 triggers concurrent marking → Mixed GC
- 90s+: Mixed GC cannot reclaim fast enough → **Full GC triggers**

**Panel: GC Pause Duration (rate)**
- First Full GC: ~1800ms spike. Not a blip — 1.8 seconds where your app serves zero requests.
- Subsequent Full GCs: every 30-45s as heap refills

**Panel: HTTP Request Latency (p99)**
- 0-30s: Stable ~600ms (WireMock fixedDelay)
- 30-60s: p99 starts climbing (GC pauses adding to tail latency)
- 90s+: p99 = 5000-28000ms. k6 `latency under 30s` check starts failing.

**Panel: HTTP Error Rate (5xx)**
- 90s+: Errors appear as Spring's HTTP thread pool fills with threads waiting to resume after GC pause. Some requests timeout before the JVM resumes.

#### Watch the GC Log

In a separate terminal (while load test runs):
```bash
tail -f gc-logs/gc-bad.log | grep -E "Pause|Full|GC\("
```

You will see:
```
[92.341s][info][gc] GC(142) Pause Full (G1 Compaction Pause) 487M->201M(512M) 1843.221ms
```

This is the **Full GC** event. Break it down:
- `487M->201M(512M)`: heap went from 487MB used to 201MB used (512MB max)
- `1843.221ms`: **1.84 seconds of stop-the-world pause**
- During this 1.84s: k6 receives no responses, HTTP connections time out, errors are logged

#### Watch the App Log

```bash
# In the app terminal, look for these lines:
[BAD] HIGH HISTORY SIZE: sessionId=session-bad-3-0 historySize=14 — token cost is O(n²)!
```

The historySize climbing is the diagnostic signal: 2 → 4 → 6 → 8 → 10 → 12 → 14 → 16.
Each increment means 2 more full LLM responses (~8000 chars each) are included in the next request.

**Token math:**
- Turn 1: ~500 input tokens (user question only)
- Turn 8: ~500 + (7 × 2048 response tokens) = ~14,836 input tokens
- 20 sessions × 14,836 tokens = 296,720 tokens being processed simultaneously
- Each turn allocates: 14,836 tokens × ~4 bytes/token = ~57KB of String data per session

---

### Part 2: Capture the OTel Trace

While the load test is running (or after a cascade), open Jaeger to correlate traces with the GC events.

#### Step 1: Open Jaeger UI

Navigate to: http://localhost:16686

- **Service**: `agent-gc-demo-BAD` (set by `application-bad.yml`)
- Click **Find Traces**
- Sort by **Most Recent** or **Longest First**
- Look for traces with red (ERROR) status or duration > 5000ms

#### Step 2: Read the gen_ai.* Attributes

Click on a slow or failed trace. Expand the `POST /api/bad/chat` span. In the **Tags** section:

```
gen_ai.system             = openai
gen_ai.request.model      = gpt-4o
gen_ai.usage.input_tokens = 14836      ← this grows every turn! (the O(n²) signal)
gen_ai.usage.output_tokens = 2048
gen_ai.operation.name     = chat
http.request.method       = POST
http.response.status_code = 200
```

**The `gen_ai.usage.input_tokens` value is the smoking gun.** In the first turn of a session it will be ~500. By turn 8 it will be ~14,000-16,000. This is visible in OTel traces because `spring-ai-opentelemetry` automatically instruments ChatClient calls and records token usage in the span.

#### Step 3: See What OTel CANNOT Tell You

The trace correctly shows:
```
AgentController.badChat     18,432ms  ERROR
  └── ChatClient.call       18,200ms  ERROR (timeout)
        └── HTTP POST /v1/chat/completions   (never received response)
```

But OTel cannot show:
- That a **G1 Full GC pause ran for 1.84s** DURING the ChatClient.call span
- That **19 other threads** were BLOCKED on `BadTokenBudgetManager.consume()` simultaneously
- That the LLM HTTP connection timed out because the **JVM was completely paused**
- The JVM-level cause is invisible to the distributed trace

This is precisely why you need the flamegraph — OTel shows the WHAT (slow span, error), the flamegraph shows the WHY (GC pause, lock contention).

#### Step 4: PromQL to Visualize Token Growth

In Grafana → Explore → Prometheus, run:
```promql
# Input token rate (growing in bad mode, constant in good mode)
rate(gen_ai_client_token_usage_total{token_type="input"}[30s])

# Compare input vs output token rates
rate(gen_ai_client_token_usage_total[30s])
```

In bad mode: the input token rate climbs steadily as history grows.
In good mode: the input token rate stabilizes after the first few turns.

---

### Part 3: Capture the eBPF Flamegraph

async-profiler uses Linux perf_events (eBPF on modern kernels) to collect stack traces from the running JVM without requiring code instrumentation.

#### Step 1: Ensure async-profiler is Installed

```bash
./scripts/download-profiler.sh
./profiler/asprof --version
# Expected: Async-profiler 3.0 ...
```

**Linux permission setup (if needed):**
```bash
# Temporary (reverts on reboot):
sudo sysctl kernel.perf_event_paranoid=1

# Persistent:
echo 'kernel.perf_event_paranoid=1' | sudo tee -a /etc/sysctl.conf
sudo sysctl -p

# Alternative: run profiler as root
sudo ./profiler/asprof -d 60 -e wall -f flamegraphs/wall.html $(jps | grep agent-gc-demo | cut -d' ' -f1)
```

**macOS:** Works without root (uses JVMTI sampling, not perf_events).

**Docker/container:** Add to container flags:
```
--cap-add SYS_ADMIN
# or (newer kernels):
--cap-add PERF_EVENT
```

#### Step 2: Start Load Test and Profiler Together

```bash
# Terminal 1: App already running (./scripts/run-bad.sh)

# Terminal 2: k6 load test
k6 run load-test/agent-load-test.js &

# Terminal 3: Wait 30s for load to build, then profile (60 second window)
sleep 30 && ./scripts/profile-wall.sh 60
```

The 60-second window captures the system during the GC cascade — the most dramatic flamegraph.

#### Step 3: Read the Wall-Clock Flamegraph

Open the generated HTML file in your browser (`flamegraphs/wall-YYYYMMDD-HHMMSS.html`).

**How to read wall-clock flamegraphs:**

The X-axis represents time (or in aggregate mode: cumulative sample count, proportional to time). The Y-axis is the call stack depth. Wider frames = more time spent.

**1. The BLOCKED Band (most important in bad mode)**

Look for a wide, flat colored band near the middle or bottom of many stacks, labeled with something like:
```
sun.misc.Unsafe.park
  └── java.util.concurrent.locks.LockSupport.park
        └── java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject.await
              └── ... OR ...
        └── com.example.agentdemo.budget.BadTokenBudgetManager.consume  ← THIS
```

In bad mode with 20 VUs: this band will span 30-50% of the total flamegraph width. Each pixel of width represents a thread-sample where that thread was blocked. **Width = time threads spent waiting for `BadTokenBudgetManager`'s lock.**

**2. GC Thread Activity**

Look for frames rooted in `VM Thread` or labeled:
```
G1 concurrent mark
G1 concurrent cleanup
G1 young collection
```

Wide GC thread frames mean the JVM is spending significant time on GC work. During a Full GC, you will see ALL application threads showing a safepoint wait:
```
java.lang.Thread.sleep  (or any other blocking call)
  └── [safepoint]   ← JVM paused this thread here
```

**3. Normal Request Handling**

Healthy request stacks look like:
```
org.apache.tomcat.util.net.NioEndpoint$Poller.run
  └── org.springframework.web.servlet.DispatcherServlet.doDispatch
        └── AgentController.badChat
              └── BadAgentService.chat
                    └── ChatClient.call
                          └── HTTP client (waiting for WireMock response)
```

These are RUNNABLE threads actively waiting on network I/O (normal, expected).

**4. Thread State Color Key (in async-profiler HTML output)**

- **Green/Teal**: Runnable (on CPU or in system call)
- **Orange/Red**: Blocked (waiting for monitor)
- **Yellow**: In native code
- **Purple**: Waiting (parked in thread pool)

#### Step 4: Capture the Allocation Flamegraph

```bash
./scripts/profile-alloc.sh 60
```

Open the allocation flamegraph. The width represents **bytes allocated** (not time).

Look for:
```
com.fasterxml.jackson.databind.ObjectMapper.readValue
  └── ... (Jackson internals)
        └── java.lang.String.<init>      ← the LLM response strings
              └── byte[]                 ← underlying byte arrays
```

In bad mode: the `String` and `byte[]` frames will be proportional to the accumulated history size (growing each turn).

In good mode: same allocation pattern but **constant** across turns (bounded context).

#### Step 5: Capture the Lock Flamegraph

```bash
./scripts/profile-lock.sh 60
```

In bad mode, `BadTokenBudgetManager.consume()` will appear as a very wide frame.
In good mode, it will be completely absent (AtomicLong uses no monitor).

```
BAD mode lock flamegraph:
  BadTokenBudgetManager.consume   [============================================] 78%
  other locks                     [====] 8%

GOOD mode lock flamegraph:
  (minimal, only framework locks) [====] 4%
```

#### Step 6: Correlate OTel Traces with the Flamegraph

For time-correlated analysis, capture a JFR recording:
```bash
PID=$(jps | grep agent-gc-demo | cut -d' ' -f1)
./profiler/asprof -d 60 -e wall -o jfr -f flamegraphs/recording.jfr "$PID"
```

Open `flamegraphs/recording.jfr` in **Java Mission Control** (JMC):
```bash
# macOS (install via brew)
brew install --cask jmc

# Linux (download from Oracle or AdoptOpenJDK)
jmc -open flamegraphs/recording.jfr
```

In JMC's JFR Analyzer:
1. Open the **Thread** section to see thread state over time
2. Find the timestamp of a GC pause from the GC log (e.g., `[92.341s]`)
3. In the JFR timeline, navigate to JVM start + 92s
4. Observe: all application threads show BLOCKED state during that window
5. Compare thread state before (normal), during (all blocked), and after (backlog draining)

---

### Part 4: Apply the Fix

#### Step 1: Stop the Bad Mode App

`Ctrl+C` in the terminal running `run-bad.sh`

#### Step 2: Start Good Mode

```bash
./scripts/run-good.sh
```

This starts the app with:
- `-XX:+UseZGC -XX:+ZGenerational`: Concurrent GC, sub-millisecond pauses
- Same `-Xmx512m`: identical heap budget — ZGC handles it without cascades
- Spring profile `good`: activates `application-good.yml` (name: `agent-gc-demo-GOOD`)
- `GoodAgentService`: bounded retrieve window (6 messages)
- `GoodTokenBudgetManager`: AtomicLong, no locking

#### Step 3: Run Same Load Test

```bash
k6 run -e MODE=good load-test/agent-load-test.js
```

Note: The k6 scenario in the config file runs `badAgent` which routes to `/api/bad/chat`. When `MODE=good` is set, `badAgent()` uses `/api/good/chat` (controlled by the `endpoint` variable in the script). This lets you compare the exact same load pattern against the good implementation.

#### Step 4: Observe the Difference in Grafana

| Metric | BAD mode | GOOD mode |
|--------|----------|-----------|
| Heap Used | Climbs to 90%+ | Plateaus at 40-50% |
| GC Pause (rate) | Spikes 0.05-0.2 s/s | Near zero |
| p99 Latency | 5000-28000ms | Stable 600-800ms |
| Error Rate | 5-30% | 0% |
| Live Threads | Climbs to 150+ | Stable ~30 |

#### Step 5: Capture Good Mode Flamegraphs and Compare

```bash
# Profile good mode (same duration as bad mode profile)
./scripts/profile-wall.sh 60
./scripts/profile-lock.sh 60
```

Compare side-by-side:
- **Wall-clock**: BLOCKED band absent (no lock contention) or very thin
- **Lock**: BadTokenBudgetManager absent (AtomicLong not a monitor)
- **Allocation**: Same pattern but same size every turn (bounded context)

---

### Part 5: GC Log Analysis (Advanced)

After running both modes, compare the GC logs directly.

#### Bad Mode Log Analysis

```bash
# Count Full GC events
grep -c "Pause Full" gc-logs/gc-bad.log

# Show all Full GC events with duration
grep "Pause Full" gc-logs/gc-bad.log

# Show the longest pause
grep "Pause Full" gc-logs/gc-bad.log | sort -t'(' -k3 -n | tail -5

# Show total GC time (sum of all pause durations)
grep "Pause" gc-logs/gc-bad.log | grep -oE '[0-9]+\.[0-9]+ms' | \
  awk -F'ms' '{sum += $1} END {printf "Total GC pause time: %.1fms\n", sum}'
```

Expected output from bad mode:
```
[92.341s][info][gc] GC(142) Pause Full (G1 Compaction Pause) 487M->201M(512M) 1843.221ms
[134.891s][info][gc] GC(198) Pause Full (G1 Compaction Pause) 499M->198M(512M) 2104.443ms
[176.234s][info][gc] GC(251) Pause Full (G1 Compaction Pause) 503M->195M(512M) 1967.891ms
```

Three Full GC events in 3 minutes of load testing = ~6 seconds of total stop-the-world time.

#### Good Mode Log Analysis

```bash
# ZGC shows only concurrent phases and minor pauses
grep "Pause" gc-logs/gc-good.log

# Expected: only Young/Minor pauses, all <5ms
grep -oE 'Pause [A-Za-z]+ \([A-Za-z ]+\) [0-9]+M->[0-9]+M\([0-9]+M\) [0-9.]+ms' gc-logs/gc-good.log | head -20
```

Expected output from good mode (ZGC):
```
[12.341s][info][gc] GC(12) Pause Young (Minor) 124M->98M(512M) 2.1ms
[24.891s][info][gc] GC(23) Pause Young (Minor) 134M->99M(512M) 1.8ms
[37.456s][info][gc] GC(34) Pause Young (Minor) 128M->96M(512M) 2.3ms
```

All pauses under 5ms. No Full GC. No `Compaction Pause`. ZGC's concurrent phases (shown as `[concurrent]` events in the log) run alongside the application without stopping it.

---

## Troubleshooting

### WireMock Not Starting

```bash
docker compose logs wiremock

# If port 8089 is already in use:
# Edit docker-compose.yml, change "8089:8080" to "8090:8080"
# Update application.yml: LLM_BASE_URL: http://localhost:8090

# Verify WireMock is responding:
curl http://localhost:8089/__admin/mappings | python3 -m json.tool
```

### async-profiler Permission Denied (Linux)

```bash
# Check current value (2 = restricted, 1 = allowed for own processes, -1 = unrestricted)
cat /proc/sys/kernel/perf_event_paranoid

# Set to 1 (allows non-root profiling)
sudo sysctl kernel.perf_event_paranoid=1

# If you get "perf_event_open failed: Operation not permitted" even with paranoid=1:
sudo ./profiler/asprof -d 60 -e wall -f flamegraphs/wall.html $(jps | grep agent-gc | cut -d' ' -f1)
```

### Grafana Shows "No Data"

```bash
# 1. Check the app is exposing metrics:
curl -s http://localhost:8080/actuator/prometheus | grep jvm_memory_used_bytes | head -3

# 2. Check Prometheus is scraping successfully:
curl -s http://localhost:9090/api/v1/targets | python3 -m json.tool | grep -A5 '"health"'

# 3. Check Prometheus can reach the app:
docker compose exec prometheus wget -qO- http://host.docker.internal:8080/actuator/prometheus | head -5

# 4. On Linux, verify host.docker.internal is mapped:
docker compose exec prometheus cat /etc/hosts | grep host.docker.internal
# Should show: 172.17.0.1  host.docker.internal (or similar)
```

### GC Cascade Not Visible (Load Too Light)

```bash
# Increase VUs to put more pressure on the heap:
k6 run --vus 40 --duration 3m load-test/agent-load-test.js

# Or force faster history accumulation with more turns:
k6 run --vus 20 --duration 3m -e TURNS=12 load-test/agent-load-test.js

# Or reduce Java heap size to trigger GC sooner:
# Edit run-bad.sh: change -Xmx512m to -Xmx256m
```

### Jaeger Traces Missing gen_ai.* Attributes

The `gen_ai.*` attributes require `spring-ai-opentelemetry` on the classpath AND the observation configuration enabled:

```yaml
# application.yml — must be present:
spring:
  ai:
    chat:
      observations:
        include-input: true
        include-output: true
```

Verify the attribute is being exported:
```bash
# In Jaeger UI, click on any span from agent-gc-demo-BAD
# Expand "Tags" section
# You should see: gen_ai.system, gen_ai.request.model, gen_ai.usage.*

# If attributes are missing, check the startup log for:
# "GenAI observations enabled"
curl -s http://localhost:8080/actuator/metrics | python3 -m json.tool | grep gen_ai
```

### ZGC Not Available

ZGC with Generational mode requires Java 21. Verify:
```bash
java -version
# Must show: openjdk version "21..."

# Test ZGC flags work:
java -XX:+UseZGC -XX:+ZGenerational -version
# If error: "Unrecognized VM option 'ZGenerational'" → you need Java 21+
```

### Virtual Thread Carrier Pinning

If you see the following in the app log when running with `-Djdk.tracePinnedThreads=full`:
```
Thread[#XX,ForkJoinPool-1-worker-X,5,main]
    com.example.agentdemo.budget.BadTokenBudgetManager.consume(BadTokenBudgetManager.java:XX) <== monitors:1
```

This means a virtual thread is pinned to its carrier while inside the `synchronized` block. In Java 21, virtual threads cannot unmount from their carrier thread while holding a monitor. This is an additional penalty of the `synchronized` pattern beyond regular thread blocking — it prevents carrier thread reuse, reducing the scalability benefit of virtual threads.

The fix: `GoodTokenBudgetManager` uses `AtomicLong` which has no monitor and does not pin virtual threads.

---

## JVM Flags Reference

| Flag | Mode | Purpose |
|------|------|---------|
| `-XX:+UseG1GC` | BAD | G1 collector — stop-the-world Full GC under heap pressure |
| `-XX:G1HeapRegionSize=1m` | BAD | 1MB regions — small enough that LLM response strings are NOT humongous |
| `-XX:InitiatingHeapOccupancyPercent=45` | BAD | Trigger concurrent marking when heap is 45% full (default) |
| `-XX:+UseZGC` | GOOD | Use Z Garbage Collector |
| `-XX:+ZGenerational` | GOOD | Enable Generational ZGC (better throughput, still <1ms pauses) |
| `-Xms256m` | Both | Initial heap — set to same as max to avoid resizing overhead |
| `-Xmx512m` | Both | Max heap — small to make GC pressure visible faster |
| `-XX:+PreserveFramePointer` | Both | **Required** for accurate async-profiler frame pointer unwinding |
| `-Xlog:gc*,safepoint:file=...` | Both | GC logging to file for post-mortem analysis |
| `-Xlog:gc*:stdout:...` | Both | Also print GC events to console for live monitoring |
| `-Djdk.tracePinnedThreads=full` | Both | Log virtual thread carrier pinning events (diagnostic) |

---

## async-profiler Quick Reference

```bash
# Find the PID of the running app
jps | grep agent-gc-demo

# Wall-clock (includes ALL thread states including BLOCKED — use this first)
./profiler/asprof -d 60 -e wall -f flamegraphs/wall.html <PID>

# CPU-only (excludes BLOCKED threads — use to find CPU hot spots only)
./profiler/asprof -d 60 -e cpu -f flamegraphs/cpu.html <PID>

# Allocation (heap object creation — source of GC pressure)
./profiler/asprof -d 60 -e alloc -f flamegraphs/alloc.html <PID>

# Lock contention (Java monitor waits — reveals synchronized bottlenecks)
./profiler/asprof -d 60 -e lock -f flamegraphs/lock.html <PID>

# JFR output (for Java Mission Control time-correlated view)
./profiler/asprof -d 60 -e wall -o jfr -f flamegraphs/recording.jfr <PID>

# Wall + allocation combined (reveals both blocking AND allocation simultaneously)
./profiler/asprof -d 60 -e wall --alloc 512k -f flamegraphs/wall-alloc.html <PID>

# Live profiling output (print top methods every 10s, don't save flamegraph)
./profiler/asprof -d 60 -e cpu --output flat <PID>
```

**Profiling tip for the demo:** Run `profile-wall.sh 60` during the GC cascade (after ~90s of bad mode load). This captures the worst-case flamegraph showing all three problems simultaneously:
1. Wide BLOCKED band (lock contention)
2. GC threads visible (GC pressure)
3. Safepoint waits (stop-the-world impact)

---

## Credits & Further Reading

- **async-profiler**: https://github.com/async-profiler/async-profiler
  - Andrei Pangin's blog on wall-clock vs CPU profiling: https://krzysztofslusarski.github.io/2022/12/12/async-manual.html
- **Spring AI**: https://docs.spring.io/spring-ai/reference/
- **Spring AI Observability**: https://docs.spring.io/spring-ai/reference/observability/index.html
- **OTel GenAI Semantic Conventions**: https://opentelemetry.io/docs/specs/semconv/gen-ai/
- **ZGC documentation**: https://wiki.openjdk.org/display/zgc
- **G1GC tuning guide**: https://docs.oracle.com/en/java/technologies/javase/hotspot-gc-overview.html
- **Virtual thread pinning (JEP 444)**: https://openjdk.org/jeps/444
- **JVM Anatomy Quarks (Aleksey Shipilev)**: https://shipilev.net/jvm/anatomy-quarks/
- **Flamegraph methodology (Brendan Gregg)**: https://www.brendangregg.com/flamegraphs.html
