# Agent GC Demo

Demo for the JavaFest 2026 session on how an AI agent changes JVM behaviour. A Spring AI tool-calling agent talks to a mock LLM. The same running JVM can be switched between a **baseline** (naive) configuration and a **tuned** one with one HTTP call, so a single load test and a single Grafana timeline show the problem and the fix.

> **Status of the numbers in this document:** they are estimates derived from reading the code, not measurements. Do a rehearsal run and calibrate (see [Calibrating](#calibrating-for-your-machine)).

## What the demo shows

| | Baseline | Tuned |
|---|---|---|
| History kept and re-sent to the LLM | Unbounded (`memory-mode: unbounded`) | Last 6 messages (`window`) |
| Tool results | Full size, stored in the session history | Capped at 8 KB (`max-tool-result-kb: 8`) |
| Idle sessions | Never evicted (`session-ttl-seconds: 0`) | Evicted after the TTL |
| Shared token budget | `synchronized`, monitor held 5 ms per update | `AtomicLong`, lock-free |
| JVM | G1, `-Xms512m -Xmx512m` | **Same JVM, same flags** |

The fix is applied to the running process, so only the application behaviour changes between the two phases. The GC is deliberately **not** changed: a collector cannot reclaim data the application still references.

## How the agent behaves

- `POST /api/chat` with `{"sessionId": "...", "message": "..."}` runs one user turn.
- One turn is **4 LLM round trips**: 3 `fetchRecords` tool calls (the mock asks for them) plus the final answer.
- Each tool result is `tool-result-kb` (default 40 KB) of JSON. In baseline it is also appended to the session history, so about 128 KB is retained per turn and about 1 MB per 8-turn session.
- The request body is re-serialised on every round trip and grows with the history. `demo.llm.request.bytes` records its size. At turn 8 it is about 1 MB.
- The mock derives `usage.prompt_tokens` as `bodyBytes / 4`. At turn 8 that is about 250K tokens, more than a real model's context window. A real model would reject it; say so when presenting.
- Mock latency is a fixed 500 ms regardless of payload size, so a healthy turn takes about 2 s and any extra latency comes from the JVM, not the "LLM".

## Prerequisites

- Java 21 (ZGC Generational requires 21+; `-XX:+ZGenerational` is only needed on 21-22)
- Maven 3.9+
- Docker with Compose
- [k6](https://k6.io/docs/get-started/installation/)
- Linux or macOS for async-profiler (it does not run on Windows). The `.sh` scripts need bash.

```bash
./scripts/download-profiler.sh && ./profiler/asprof --version
# Linux: allow perf events
sudo sysctl kernel.perf_event_paranoid=1
```

## Components

```
k6 ──POST /api/chat──▶ Spring AI agent :8080 ──POST /v1/chat/completions──▶ mock LLM :8089 (docker)
                          │  ├─ /actuator/prometheus ◀── Prometheus :9090 (2s scrape) ◀── Grafana :3000
                          │  └─ OTLP traces (:4318) ──▶ Jaeger :16686
                          └─ runtime settings: /api/settings, /api/stats
```

The app runs on the host so a profiler can attach to it and GC logs land next to the project. Prometheus reaches it through `host.docker.internal`.

## Quick start

```bash
docker compose up -d                 # mock-llm, Jaeger, Prometheus, Grafana
mvn clean package -DskipTests
chmod +x scripts/*.sh                # first time only
./scripts/run-bad.sh                 # terminal 2: starts the app, baseline config
k6 run load-test/agent-load-test.js  # terminal 3
```

Run the scripts from the project root: GC logs, dumps and flamegraphs are written to relative paths (`gc-logs/`, `dumps/`, `flamegraphs/`).

Check the baseline before starting load:

```bash
curl -s localhost:8080/api/settings   # memoryMode UNBOUNDED, budgetMode SYNCHRONIZED, maxToolResultKb 0
curl -s localhost:8080/api/stats      # activeSessions, retainedChars, tokensConsumed
```

## Runtime settings

All settings can be changed without a restart (`DemoSettings`, ranges are validated and return 400 when out of range).

```bash
curl -X PUT localhost:8080/api/settings -H 'Content-Type: application/json' -d '{"toolResultKb":100}'
curl -X POST localhost:8080/api/settings/preset/baseline
curl -X POST localhost:8080/api/settings/preset/tuned
```

| Setting | Default | Meaning |
|---|---|---|
| `memoryMode` | `UNBOUNDED` | `UNBOUNDED` or `WINDOW` |
| `windowMessages` | 6 | Messages kept in `WINDOW` mode. Tool results count as messages, so 6 is about one turn |
| `sessionTtlSeconds` | 0 | Evict sessions idle longer than this; 0 disables |
| `budgetMode` | `SYNCHRONIZED` | `SYNCHRONIZED` or `ATOMIC` |
| `budgetHoldMillis` | 5 | Time the synchronized budget holds its monitor per update |
| `toolCalls` | 3 | Tool calls the mock requests per turn |
| `toolResultKb` | 40 | Size of each tool result |
| `maxToolResultKb` | 0 | Cap for a tool result; 0 = no cap |
| `retainToolResults` | true | Append tool results to the session history |
| `unicodeContent` | false | Put a character above U+00FF in tool results, so strings use 2 bytes per char |
| `mockDirectives` | true | Append `[demo:tool-calls=N]` for the bundled mock; set false with a real LLM |

The presets do not reset `toolResultKb`, and neither preset clears existing sessions.

---

## Demo script

### Act 1: trigger the problem

1. Make the failure fast enough for a live demo (about 2.7 MB/s retained at 20 VUs, estimated):

   ```bash
   curl -X PUT localhost:8080/api/settings -H 'Content-Type: application/json' -d '{"toolResultKb":100}'
   ```

   With the defaults (40 KB) growth is about 1 MB/s, which is too slow to reach an OOM in a few minutes on a 512 MB heap.
2. Start load for long enough to cover the fix too: `DURATION=8m k6 run load-test/agent-load-test.js`
3. In other terminals:

   ```bash
   watch -n2 'curl -s localhost:8080/api/stats'
   tail -f gc-logs/gc-g1.log | grep -E "Pause|To-space|Humongous"
   ```

   `retainedChars` and `activeSessions` only go up. That is the leak: k6 starts a new session each iteration and nothing evicts the old ones.

**Strings to look for, roughly in order**

1. `Pause Young (Concurrent Start) (G1 Humongous Allocation)`. Request bodies over 512 KB are humongous with 1 MB regions.
2. `Pause Young ... To-space exhausted` (evacuation failure).
3. `Pause Full (G1 Compaction Pause) 5xxM->4xxM(512M) NNNNms`. Note how little it frees: the data is live.
4. `java.lang.OutOfMemoryError: Java heap space`. `AgentController` only catches `Exception`, so Tomcat logs `Servlet.service() ... threw exception [Handler dispatch failed: java.lang.OutOfMemoryError: Java heap space]` and the client gets a 500. A heap dump lands in `dumps/`.
5. k6: `FAIL vu=... status=500` and `request timeout` lines once a turn exceeds 35 s.

G1 has no "GC overhead limit exceeded" error (that is Parallel GC only).

**Grafana** (dashboard "Agent GC Demo", http://localhost:3000)

| Panel | Expected |
|---|---|
| Heap used | Climbs toward the max line; the post-GC floor rises |
| GC pause rate / count | Frequent, then multi-second Full GCs |
| p99 latency | About 2 s, then climbing to tens of seconds |
| Request rate | Dips during Full GCs |
| 5xx rate | Appears near OOM |

A Full GC longer than the 2 s scrape timeout shows up as a gap in Grafana.

Panels worth adding, because they show the cause rather than the symptom: `demo_sessions_retained_chars`, `demo_sessions_active`, `demo_llm_request_bytes_max`, `jvm_gc_live_data_size_bytes`, `rate(jvm_gc_memory_allocated_bytes_total[30s])`, `jvm_gc_pause_seconds_max`.

### Act 2: traces in Jaeger

Service `agent-gc-demo` at http://localhost:16686. Only 10% of requests are traced by default; set `TRACING_SAMPLING=1.0` when starting the app to trace everything. Use the Min Duration filter (e.g. 5s) to find slow traces.

A healthy trace has one `POST /api/chat` server span, a chat-client span, 4 sequential chat spans of about 500 ms each, 3 tool spans and the HTTP client spans. Look at `gen_ai.usage.input_tokens` on the chat spans: it steps up across the 4 calls within a turn and again across turns. (Exact span and attribute names depend on the Spring AI version; check them in the UI.)

What traces cannot show: the server span is much longer than the sum of its children. That gap is GC pauses and lock waits, and a trace cannot attribute it.

### Act 3: profile it

```bash
./scripts/profile-wall.sh 60        # wall-clock: where threads spend time, including blocked
./scripts/profile-lock.sh 60        # monitor contention
./profiler/asprof -d 60 -e alloc -f flamegraphs/alloc.html $(jps -l | grep agent-gc-demo | cut -d' ' -f1)
```

At 20 VUs the lock band is thin: the budget monitor is held 5 ms once per turn, so at about 9 req/s it is busy only ~5% of the time (estimate). Raise `budgetHoldMillis` before profiling to make it visible; see [Variants](#variants). Search the lock flamegraph for `SynchronizedTokenBudget`. Allocation shows JSON serialisation and array copying proportional to history size.

### Act 4: apply the fix, live

```bash
./scripts/apply-fix.sh
```

This applies the `tuned` preset and lowers the session TTL to 15 s. Without the lower TTL, sessions that already leaked are only freed after 120 s idle, and `WINDOW` mode only trims sessions that are touched again.

Expected on the same timeline:

- `retainedChars` and `activeSessions` fall within about 20 s.
- `demo_llm_request_bytes_max` drops from 1-2 MB to tens of KB.
- Used heap falls after the next G1 marking and mixed GCs (used heap lags the live set).
- Pauses return to milliseconds, p99 returns to about 2 s, 5xx stops, and input tokens stay flat in Jaeger.
- A new lock profile no longer shows the budget monitor.

Caveats to state honestly: a window of 6 messages is roughly one turn, because tool results count as messages. The realistic fix is summarising history and not retaining raw tool results.

### Variants

| Goal | How |
|---|---|
| Lock contention dominates | `budgetHoldMillis` = 50 (about 45% utilisation at 9 req/s; 100 saturates the lock), window mode with a TTL so the heap stays healthy |
| Request-thread starvation | `TOMCAT_MAX_THREADS=30 ./scripts/run-bad.sh`, then `VUS=60 k6 run ...` |
| Compact strings vs UTF-16 | `unicodeContent` = true doubles retained memory per character |
| ZGC epilogue | `GC=zgc ./scripts/run-bad.sh` with the baseline config. It will still stall and OOM, which is the point; check that `jvm_gc_pause_seconds` is populated under ZGC |
| Virtual threads | `SPRING_THREADS_VIRTUAL_ENABLED=true`. On JDK 21-23 a virtual thread blocked in `synchronized` pins its carrier (`-Djdk.tracePinnedThreads=full`); JDK 24+ (JEP 491) no longer pins, but the monitor contention remains |

### Calibrating for your machine

Time to failure is roughly `(heap max - baseline heap) / retained growth`. Baseline heap for Spring Boot plus Spring AI is on the order of 100-150 MB. Run the load once, watch `retainedChars` rate in `/api/stats`, and adjust `toolResultKb`, `VUS` or `-Xmx` until the failure arrives at the point in your talk you want. Keep a recorded run or screenshots as a fallback; OOM timing on a shared laptop is not deterministic.

## k6 options

```bash
k6 run load-test/agent-load-test.js                   # 20 VUs, 20 s ramp + 8 min, 8 turns per session
VUS=60 DURATION=4m k6 run load-test/agent-load-test.js
k6 run -e RUN_ID=rehearsal1 load-test/agent-load-test.js
```

`RUN_ID` keeps session IDs unique per run. Without it, two runs against the same JVM would share session IDs. Environment: `BASE_URL`, `TURNS`, `VUS`, `DURATION`, `RUN_ID`. Thresholds: `http_req_failed rate<0.01` and `agent_latency p(95)<3000`; both fail during the meltdown and pass after the fix.

## Mock LLM

`src/main/java/com/example/agentdemo/mock/MockLlmServer.java` is a JDK-only OpenAI-compatible endpoint, run by Docker Compose in its own container so its allocations stay out of the app's GC logs. It can also run standalone: `java src/main/java/com/example/agentdemo/mock/MockLlmServer.java`.

Environment (set in `docker-compose.yml` or `docker compose` env): `MOCK_PORT` (8089), `MOCK_LATENCY_MS` (500), `MOCK_REPLY_CHARS` (8000), `MOCK_TOOL_CALLS` (0), `MOCK_REPLY_UNICODE` (false). Only the first three are passed through by the compose file. The app asks for tool calls with a `[demo:tool-calls=N]` directive in the user message.

## Troubleshooting

**Grafana shows "No data"**

```bash
curl -s localhost:8080/actuator/prometheus | grep jvm_memory_used_bytes | head -3
curl -s localhost:9090/api/v1/targets          # agent-gc-demo should be "up"
```

On Linux the Prometheus container maps `host.docker.internal` through `extra_hosts` in the compose file. If the app runs on a different machine than Docker, change the target in `prometheus/prometheus.yml`.

**k6 gets 404s or 500s**: check that the app is up (`/actuator/health`) and that you are using `/api/chat`. The old `/api/bad/chat` and `/api/good/chat` endpoints no longer exist.

**Mock LLM not responding**: `docker compose logs mock-llm`, `curl localhost:8089/health`. If port 8089 is taken, change the mapping in `docker-compose.yml` and set `LLM_BASE_URL`.

**No traces in Jaeger**: sampling is 10% by default (`TRACING_SAMPLING`). Check that port 4318 is reachable from the app.

**async-profiler `perf_event_open` errors**: `sudo sysctl kernel.perf_event_paranoid=1` or run the profiler as root.

**GC log location**: `gc-logs/gc-g1.log` (or `gc-zgc.log`) relative to the directory you started `run-bad.sh` from. It rotates (5 files of 50 MB) and is overwritten on restart; copy it if you want to keep a run.

## JVM flags (`scripts/run-bad.sh`)

| Flag | Purpose |
|---|---|
| `-Xms512m -Xmx512m` | Fixed small heap: pressure shows quickly and there is no resize noise |
| `-XX:+UseG1GC -XX:G1HeapRegionSize=1m` | Default collector; 1 MB regions, so objects over 512 KB are humongous |
| `-XX:+UseZGC -XX:+ZGenerational` | Used when `GC=zgc` |
| `-XX:+PreserveFramePointer` | Better stack unwinding for async-profiler |
| `-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=dumps` | Keep a dump when the OOM happens |
| `-Xlog:gc*,safepoint:file=...` and `-Xlog:gc*:stdout` | GC log to file and console |
| `-Djdk.tracePinnedThreads=full` | Only relevant with virtual threads enabled (JDK 21-23) |

## Further reading

- async-profiler: https://github.com/async-profiler/async-profiler
- Spring AI observability: https://docs.spring.io/spring-ai/reference/observability/index.html
- OTel GenAI semantic conventions: https://opentelemetry.io/docs/specs/semconv/gen-ai/
- JEP 444 (virtual threads) and JEP 491 (synchronize virtual threads without pinning)
- Aleksey Shipilev, JVM Anatomy Quarks: https://shipilev.net/jvm/anatomy-quarks/
- Brendan Gregg, flame graphs: https://www.brendangregg.com/flamegraphs.html
