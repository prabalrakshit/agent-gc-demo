#!/usr/bin/env bash
# run-bad.sh — Start the agent-gc-demo with the BASELINE (naive) configuration.
#
# The application starts with unbounded session history, no session eviction, uncapped tool
# results and a synchronized token budget (see src/main/resources/application.yml). The fix is
# NOT a restart: apply it to the running JVM with ./scripts/apply-fix.sh.
#
# JVM: G1, -Xms512m -Xmx512m. A small heap makes pressure visible quickly. Fixed size avoids
# heap-resize noise and keeps the "max" line in Grafana flat.
#
# Optional environment variables:
#   GC=zgc               use Generational ZGC instead of G1 (epilogue only; it does not fix a leak)
#   TRACING_SAMPLING=1.0 sample every trace (default 0.1)
#   TOMCAT_MAX_THREADS=30 shrink the request thread pool (thread-starvation variant)
#   LLM_BASE_URL=...     mock LLM endpoint (default http://localhost:8089)
#
# GC log:     gc-logs/gc-g1.log (or gc-zgc.log), relative to the directory you run this from
# Heap dumps: dumps/ (written on OutOfMemoryError)
#
# Run from the project root:  ./scripts/run-bad.sh

set -euo pipefail

JAR=$(ls target/agent-gc-demo-*.jar 2>/dev/null | head -1 || true)
if [[ -z "$JAR" ]]; then
  echo "ERROR: No JAR found in target/. Run this from the project root after building:"
  echo "  mvn clean package -DskipTests"
  exit 1
fi

GC=${GC:-g1}
case "$GC" in
  g1)  GC_FLAGS="-XX:+UseG1GC -XX:G1HeapRegionSize=1m" ;;
  zgc) GC_FLAGS="-XX:+UseZGC -XX:+ZGenerational" ;;
  *)   echo "ERROR: GC must be g1 or zgc (got '$GC')"; exit 1 ;;
esac
GC_LOG="gc-logs/gc-${GC}.log"

echo "=== agent-gc-demo | baseline config | GC=$GC | -Xmx512m ==="
echo "  App:        http://localhost:8080   (settings: GET /api/settings, stats: GET /api/stats)"
echo "  Grafana:    http://localhost:3000"
echo "  Jaeger:     http://localhost:16686"
echo "  Prometheus: http://localhost:9090"
echo "  GC log:     $GC_LOG"
echo "  Load:       k6 run load-test/agent-load-test.js"
echo "  Fix:        ./scripts/apply-fix.sh"
echo ""

mkdir -p gc-logs flamegraphs dumps

# shellcheck disable=SC2086
exec java \
  -Xms512m \
  -Xmx512m \
  $GC_FLAGS \
  -XX:+PreserveFramePointer \
  -XX:+HeapDumpOnOutOfMemoryError \
  -XX:HeapDumpPath=dumps \
  -Djdk.tracePinnedThreads=full \
  -Xlog:gc*,safepoint:file="$GC_LOG":time,uptime,level,tags:filecount=5,filesize=50m \
  -Xlog:gc*:stdout:time,uptime,level,tags \
  -DLLM_BASE_URL="${LLM_BASE_URL:-http://localhost:8089}" \
  -jar "$JAR"
