#!/usr/bin/env bash
# run-bad.sh — Start the agent-gc-demo in BAD mode.
#
# BAD mode deliberately uses:
#   - G1GC: will trigger stop-the-world Full GC pauses under heap pressure
#   - Small heap (512m): to make GC pressure visible faster during the demo
#   - -XX:+PreserveFramePointer: required for accurate async-profiler stack unwinding
#   - Unbounded InMemoryChatMemory (configured in BadAgentService.java)
#   - Synchronized token budget (BadTokenBudgetManager.java — 5ms sleep in lock)
#
# Expected demo progression (with 20 k6 VUs, 8 turns each):
#   0-30s:   Normal operation, latency ~600ms
#   30-60s:  Heap fills, first GC pauses, latency p99 starts climbing
#   60-90s:  Mixed GC cannot keep up, Full GC triggers (~1800ms pause)
#   90s+:    GC cascade — latency 5000-28000ms, errors begin, Grafana alarms red
#
# Watch the GC log:
#   tail -f gc-logs/gc-bad.log | grep -E "Pause|Full"
#
# Open Grafana: http://localhost:3000 (admin/admin)
# Open Jaeger:  http://localhost:16686

set -euo pipefail

JAR=$(ls target/agent-gc-demo-*.jar 2>/dev/null | head -1)
if [[ -z "$JAR" ]]; then
  echo "ERROR: No JAR found in target/. Build the project first:"
  echo "  mvn clean package -DskipTests"
  exit 1
fi

echo "╔══════════════════════════════════════════════════════╗"
echo "║  Starting agent-gc-demo in BAD mode                 ║"
echo "║  G1GC | -Xmx512m | synchronized lock | full history ║"
echo "╚══════════════════════════════════════════════════════╝"
echo ""
echo "  Grafana:    http://localhost:3000  (admin/admin)"
echo "  Jaeger:     http://localhost:16686"
echo "  Prometheus: http://localhost:9090"
echo "  App:        http://localhost:8080"
echo ""
echo "  Bad chat:   curl -X POST http://localhost:8080/api/bad/chat \\"
echo "              -H 'Content-Type: application/json' \\"
echo "              -d '{\"sessionId\":\"test\",\"message\":\"Hello\"}'"
echo ""
echo "  Load test:  k6 run load-test/agent-load-test.js"
echo ""

mkdir -p gc-logs flamegraphs

exec java \
  -Xms256m \
  -Xmx512m \
  -XX:+UseG1GC \
  -XX:G1HeapRegionSize=1m \
  -XX:InitiatingHeapOccupancyPercent=45 \
  -XX:+PreserveFramePointer \
  -XX:+PrintFlagsFinal \
  -Djdk.tracePinnedThreads=full \
  -Xlog:gc*,safepoint:file=gc-logs/gc-bad.log:time,uptime,level,tags:filecount=3,filesize=10m \
  -Xlog:gc*:stdout:time,uptime,level,tags \
  -Dspring.profiles.active=bad \
  -DLLM_BASE_URL=http://localhost:8089 \
  -jar "$JAR"
