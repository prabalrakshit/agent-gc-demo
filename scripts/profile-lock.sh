#!/usr/bin/env bash
# profile-lock.sh — Lock contention flamegraph using async-profiler.
#
# Lock profiling (-e lock) records the time threads spend WAITING to enter a contended Java
# monitor (synchronized) or to acquire a j.u.c lock. Frame width = total wait time of the
# threads that were blocked. The thread HOLDING the lock is not shown.
#
# In this demo the contended lock is the token budget:
#
#   Baseline (budget-mode SYNCHRONIZED):
#     TokenBudgetService.consume -> SynchronizedTokenBudget.consume   (a synchronized method)
#     It is called once per /api/chat turn, after the LLM call, and holds the monitor for
#     budgetHoldMillis (default 5 ms, see GET /api/settings) to stand in for an audit write or
#     quota lookup. Every request thread queues behind it.
#
#   Tuned (budget-mode ATOMIC):
#     TokenBudgetService.consume -> AtomicTokenBudget.consume -> LongAdder.add
#     There is no monitor, so SynchronizedTokenBudget.consume disappears from this profile.
#
# HOW WIDE WILL IT BE? Lock utilisation is roughly (requests/s) x (hold time). At 20 VUs the app
# serves about 9 req/s, so a 5 ms hold keeps the monitor busy only ~5% of the time. Waits are
# rare and short, and the frame will be THIN. To make the convoy visible, raise the hold time
# before profiling:
#
#   curl -X PUT localhost:8080/api/settings -H 'Content-Type: application/json' \
#        -d '{"budgetHoldMillis":50}'        # ~45% utilisation; 100 would saturate the lock
#
# Real-world analogues for this pattern:
#   - Rate limiters or quota trackers behind a synchronized map
#   - Audit loggers writing under a lock
#   - Caches that load on a miss inside a synchronized block (vs ConcurrentHashMap.computeIfAbsent)
#   - Hand-rolled connection pools
#
# Usage:
#   ./scripts/profile-lock.sh          # 60 seconds (default)
#   ./scripts/profile-lock.sh 120      # 120 seconds
#
# Output: flamegraphs/lock-<timestamp>.html. Rename it afterwards (e.g. lock-baseline.html) so a
# before/after pair is easy to tell apart.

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
  exit 1
fi

OUTPUT="flamegraphs/lock-$(date +%Y%m%d-%H%M%S).html"
mkdir -p flamegraphs

echo "=== Lock contention flamegraph ==="
echo "  PID:      $PID"
echo "  Duration: ${DURATION}s"
echo "  Output:   $OUTPUT"
echo ""
echo "  Make sure the k6 load test is running in another terminal."
echo "  Baseline: SynchronizedTokenBudget.consume appears (wide only if budgetHoldMillis is raised)"
echo "  Tuned:    SynchronizedTokenBudget.consume is absent (AtomicTokenBudget uses LongAdder)"
echo ""

# -e lock: record contended monitor enters (threads blocking on synchronized) and lock parks
"$PROFILER" \
  -d "$DURATION" \
  -e lock \
  -f "$OUTPUT" \
  "$PID"

echo ""
echo "Flamegraph saved: $OUTPUT"
echo ""
echo "HOW TO READ IT"
echo "  Frame width = total time threads spent WAITING for that lock (not the time it was held)."
echo "  Open the HTML and press Ctrl+F, search for: SynchronizedTokenBudget"
echo "  The matched percentage is the share of all lock-wait time spent in the budget monitor."
echo ""
echo "  Baseline: the stack reads, from the bottom,"
echo "    http-nio-8080-exec-N -> AgentController -> AgentService.chat"
echo "      -> TokenBudgetService.consume -> SynchronizedTokenBudget.consume"
echo "  Tuned: that branch is gone. Any lock frames left come from framework code and are expected."
echo ""

if command -v open &>/dev/null; then
  open "$OUTPUT"
elif command -v xdg-open &>/dev/null; then
  xdg-open "$OUTPUT"
else
  echo "Open in browser: file://$(pwd)/$OUTPUT"
fi
