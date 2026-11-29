#!/usr/bin/env bash
# profile-wall.sh — Wall-clock flamegraph using async-profiler.
#
# Wall-clock profiling samples EVERY thread at regular intervals, including:
#   - RUNNABLE threads (actually executing on CPU)
#   - BLOCKED threads (waiting for a monitor/lock)
#   - WAITING threads (parked, e.g., in thread pool queue)
#   - TIMED_WAITING threads (sleeping, in timeout waits)
#
# This is the MOST USEFUL profile for diagnosing:
#   - Thread starvation (wide BLOCKED bands)
#   - Lock contention (stacks ending in BadTokenBudgetManager.consume())
#   - GC impact (GC threads visible as wide sawtooth patterns)
#
# CONTRAST with CPU-only profiling (asprof -e cpu):
#   CPU profiling only shows RUNNABLE threads on CPU.
#   It MISSES blocked threads — exactly what we need to see in the demo.
#   Use CPU profiling AFTER diagnosing contention, to find hot code paths.
#
# Usage:
#   ./scripts/profile-wall.sh          # 60 seconds (default)
#   ./scripts/profile-wall.sh 120      # 120 seconds
#
# TIP: Start the k6 load test BEFORE running this script, then run this
# in parallel. Profile during the GC cascade for the most dramatic flamegraph.

set -euo pipefail

PROFILER="./profiler/asprof"
if [[ ! -f "$PROFILER" ]]; then
  echo "ERROR: async-profiler not found at ./profiler/asprof"
  echo "Install it with: ./scripts/download-profiler.sh"
  exit 1
fi

DURATION=${1:-60}
PID=$(jps -l 2>/dev/null | grep "agent-gc-demo" | awk '{print $1}' | head -1)

if [[ -z "$PID" ]]; then
  echo "ERROR: No agent-gc-demo process found."
  echo "Start the app first: ./scripts/run-bad.sh  OR  ./scripts/run-good.sh"
  echo ""
  echo "Running processes:"
  jps -l 2>/dev/null || true
  exit 1
fi

OUTPUT="flamegraphs/wall-$(date +%Y%m%d-%H%M%S).html"
mkdir -p flamegraphs

echo "╔═══════════════════════════════════════════════════════════╗"
echo "║  Wall-Clock Flamegraph                                   ║"
echo "╠═══════════════════════════════════════════════════════════╣"
echo "║  PID:      $PID"
echo "║  Duration: ${DURATION}s"
echo "║  Output:   $OUTPUT"
echo "╠═══════════════════════════════════════════════════════════╣"
echo "║  Make sure k6 load test is running in another terminal!  ║"
echo "╚═══════════════════════════════════════════════════════════╝"
echo ""
echo "Profiling... (press Ctrl+C to abort)"

"$PROFILER" \
  -d "$DURATION" \
  -e wall \
  --alloc 512k \
  -f "$OUTPUT" \
  "$PID"

echo ""
echo "═══════════════════════════════════════════════════════════"
echo "  Flamegraph saved: $OUTPUT"
echo "═══════════════════════════════════════════════════════════"
echo ""
echo "HOW TO READ THE WALL-CLOCK FLAMEGRAPH:"
echo ""
echo "  1. WIDE, FLAT ORANGE/RED BAND LABELED 'BLOCKED':"
echo "     → Thread starvation. Width = total blocked time."
echo "     → Hover: look for BadTokenBudgetManager.consume() in the stack."
echo "     → BAD mode: this band will be VERY wide (many threads waiting)."
echo "     → GOOD mode: this band will be absent or a thin sliver."
echo ""
echo "  2. STACKS FROM 'ForkJoinPool' OR 'tomcat-thread' ROOT:"
echo "     → Normal request handling."
echo "     → If they end in BLOCKED state: lock contention or GC pause."
echo ""
echo "  3. VM THREAD FRAMES ('G1 concurrent mark', 'VM Thread'):"
echo "     → GC work happening. Wide = GC running for a long time."
echo "     → In BAD mode with Full GC: ALL other threads show BLOCKED"
echo "       while VM Thread frames are wide."
echo ""
echo "  4. 'sun.misc.Unsafe.park' → 'AbstractQueuedSynchronizer':"
echo "     → Threads parked waiting for a lock (distinct from GC safepoint)."
echo "     → Look for the lock class name higher up in the stack."
echo ""

# Try to open in browser (macOS / Linux with xdg-open)
if command -v open &>/dev/null; then
  open "$OUTPUT"
elif command -v xdg-open &>/dev/null; then
  xdg-open "$OUTPUT"
else
  echo "Open in browser: file://$(pwd)/$OUTPUT"
fi
