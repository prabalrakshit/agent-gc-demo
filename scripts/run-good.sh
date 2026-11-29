#!/usr/bin/env bash
# run-good.sh — Start the agent-gc-demo in GOOD mode.
#
# GOOD mode uses:
#   - ZGC Generational: concurrent GC, <1ms pauses regardless of heap size
#   - Same heap size (512m): to show ZGC handles the same pressure without stalling
#   - -XX:+PreserveFramePointer: required for accurate async-profiler stack unwinding
#   - Bounded InMemoryChatMemory retrieve window of 6 (configured in GoodAgentService.java)
#   - AtomicLong token budget (GoodTokenBudgetManager.java — no locking)
#
# Expected demo progression (with 20 k6 VUs, 8 turns each):
#   0-180s:  Stable operation, latency constant ~600ms (WireMock delay)
#   No GC cascades, no errors, heap plateaus and stays constant
#
# Compare the GC logs:
#   grep "Pause Full" gc-logs/gc-bad.log     # Many long pauses in bad mode
#   grep "Pause" gc-logs/gc-good.log         # Only tiny young gen pauses in good mode
#
# After running, compare flamegraphs:
#   bad mode:  ./scripts/profile-wall.sh 60  # Shows BLOCKED threads on lock
#   good mode: ./scripts/profile-wall.sh 60  # Shows only LLM call time

set -euo pipefail

JAR=$(ls target/agent-gc-demo-*.jar 2>/dev/null | head -1)
if [[ -z "$JAR" ]]; then
  echo "ERROR: No JAR found in target/. Build the project first:"
  echo "  mvn clean package -DskipTests"
  exit 1
fi

echo "╔══════════════════════════════════════════════════════╗"
echo "║  Starting agent-gc-demo in GOOD mode                ║"
echo "║  ZGC Generational | bounded history | AtomicLong    ║"
echo "╚══════════════════════════════════════════════════════╝"
echo ""
echo "  Grafana:    http://localhost:3000  (admin/admin)"
echo "  Jaeger:     http://localhost:16686"
echo "  Prometheus: http://localhost:9090"
echo "  App:        http://localhost:8080"
echo ""
echo "  Good chat:  curl -X POST http://localhost:8080/api/good/chat \\"
echo "              -H 'Content-Type: application/json' \\"
echo "              -d '{\"sessionId\":\"test\",\"message\":\"Hello\"}'"
echo ""
echo "  Load test:  k6 run -e MODE=good load-test/agent-load-test.js"
echo ""

mkdir -p gc-logs flamegraphs

exec java \
  -Xms256m \
  -Xmx512m \
  -XX:+UseZGC \
  -XX:+ZGenerational \
  -XX:+PreserveFramePointer \
  -Djdk.tracePinnedThreads=full \
  -Xlog:gc*,safepoint:file=gc-logs/gc-good.log:time,uptime,level,tags:filecount=3,filesize=10m \
  -Xlog:gc*:stdout:time,uptime,level,tags \
  -Dspring.profiles.active=good \
  -DLLM_BASE_URL=http://localhost:8089 \
  -jar "$JAR"
