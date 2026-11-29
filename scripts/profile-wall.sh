#!/usr/bin/env bash
# profile-wall.sh — Wall-clock flamegraph using async-profiler.
#
# Wall-clock profiling samples threads at regular intervals whatever state they are in:
#   - RUNNABLE      (executing, or in a socket read)
#   - BLOCKED       (waiting to enter a monitor)
#   - WAITING       (parked, e.g. an idle thread-pool worker)
#   - TIMED_WAITING (sleeping)
# CPU profiling (-e cpu) only shows threads on a CPU, so it misses time spent waiting.
#
# What to expect for this demo:
#   - Most request-thread time is spent waiting for the mock LLM (4 round trips x ~500 ms per
#     turn), as socket reads under the HTTP client frames. That is true in BOTH the baseline
#     and the tuned phase, so it is not a before/after signal. It is the honest picture of an
#     agent: the threads are mostly waiting.
#   - Baseline: SynchronizedTokenBudget.consume shows the holder in Thread.sleep and waiters in
#     monitor-enter frames. With the default budgetHoldMillis (5 ms, once per turn) this is a
#     sliver; raise the hold time (see profile-lock.sh) to make it visible.
#   - Tuned: the SynchronizedTokenBudget frames are gone (AtomicTokenBudget uses LongAdder).
#   - Idle Tomcat workers parked in the pool queue appear as a wide band of their own. Ignore it.
#
# GC pauses are NOT well represented here. Use the GC log and Grafana for GC. For GC threads in
# a profile use CPU mode: ./profiler/asprof -e cpu --threads ... (needs perf_event_paranoid<=1).
#
# For allocation (who creates the garbage) and retention (who holds it) use the alloc profile
# and a heap dump; see the README, Act 3.
#
# Usage:
#   ./scripts/profile-wall.sh          # 60 seconds (default)
#   ./scripts/profile-wall.sh 120      # 120 seconds
#
# Start the k6 load test BEFORE running this script. Profile during the degraded phase.
# Output: flamegraphs/wall-<timestamp>.html. Rename it afterwards (e.g. wall-baseline.html).

set -euo pipefail

PROFILER="../profiler/bin/asprof"
if [[ ! -f "$PROFILER" ]]; then
  echo "ERROR: async-profiler not found at ./profiler/asprof"
  echo "Install it with: ./scripts/download-profiler.sh"
  exit 1
fi

DURATION=${1:-60}
PID=$(jps -l 2>/dev/null | grep "agent-gc-demo" | awk '{print $1}' | head -1)

if [[ -z "$PID" ]]; then
  echo "ERROR: No agent-gc-demo process found."
  echo "Start the app first: ./scripts/run-bad.sh"
  echo ""
  echo "Running processes:"
  jps -l 2>/dev/null || true
  exit 1
fi

OUTPUT="flamegraphs/wall-$(date +%Y%m%d-%H%M%S).html"
mkdir -p flamegraphs

echo "=== Wall-clock flamegraph ==="
echo "  PID:      $PID"
echo "  Duration: ${DURATION}s"
echo "  Output:   $OUTPUT"
echo ""
echo "  Make sure the k6 load test is running in another terminal."
echo "Profiling... (Ctrl+C to abort)"

# -e wall: sample all threads regardless of state. Not combined with --alloc: a single-event
# profile keeps the flamegraph meaningful (use the separate alloc profile for allocation).
"$PROFILER" \
  -d "$DURATION" \
  -e wall \
  -f "$OUTPUT" \
  "$PID"

echo ""
echo "Flamegraph saved: $OUTPUT"
echo ""
echo "HOW TO READ IT"
echo "  1. http-nio-8080-exec-N stacks: request handling. Most of their width is socket reads"
echo "     waiting for the LLM (the mock's 500 ms latency). That is expected in both phases."
echo "  2. Ctrl+F: SynchronizedTokenBudget. Baseline: a Thread.sleep frame (the holder) plus"
echo "     monitor-enter frames (the waiters). Tuned: no match."
echo "  3. Parked pool workers (Unsafe.park / LockSupport.park under the Tomcat worker loop)"
echo "     are idle threads, not a problem."
echo ""

if command -v open &>/dev/null; then
  open "$OUTPUT"
elif command -v xdg-open &>/dev/null; then
  xdg-open "$OUTPUT"
else
  echo "Open in browser: file://$(pwd)/$OUTPUT"
fi
