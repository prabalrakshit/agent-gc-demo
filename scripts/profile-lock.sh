#!/usr/bin/env bash
# profile-lock.sh — Lock contention flamegraph using async-profiler.
#
# Lock profiling records events when threads BLOCK on a Java monitor (synchronized).
# The frame width represents total time threads spent waiting for each lock.
#
# For the Spring AI demo, the lock flamegraph reveals:
#
#   BAD mode:
#     BadTokenBudgetManager.consume() will appear as a WIDE frame.
#     - Width ∝ (thread_count × sleep_duration_in_lock)
#     - With 20 threads and 5ms sleep: 19 threads × 5ms = 95ms of wait time/turn
#     - Under 3 minutes of load: total lock wait time = many seconds
#     - This is the "lock convoy" antipattern — threads queue like cars at a toll booth
#
#   GOOD mode:
#     GoodTokenBudgetManager.consume() will be ABSENT.
#     - AtomicLong.addAndGet() uses a CAS instruction, not a monitor
#     - async-profiler's lock event (Java Monitor Entered) is never triggered
#     - The entire BadTokenBudgetManager contribution disappears from the flamegraph
#
# Real-world analogues for the synchronized pattern:
#   - Rate limiters backed by synchronized HashMap<sessionId, count>
#   - Audit loggers that write to a synchronized ArrayList
#   - Caches using synchronized blocks for cache-miss loading (vs. ConcurrentHashMap.computeIfAbsent)
#   - Connection pools with synchronized pool management
#
# Usage:
#   ./scripts/profile-lock.sh          # 60 seconds (default)
#   ./scripts/profile-lock.sh 120      # 120 seconds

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
  exit 1
fi

OUTPUT="flamegraphs/lock-$(date +%Y%m%d-%H%M%S).html"
mkdir -p flamegraphs

echo "╔═══════════════════════════════════════════════════════════╗"
echo "║  Lock Contention Flamegraph                              ║"
echo "╠═══════════════════════════════════════════════════════════╣"
echo "║  PID:      $PID"
echo "║  Duration: ${DURATION}s"
echo "║  Output:   $OUTPUT"
echo "╠═══════════════════════════════════════════════════════════╣"
echo "║  TIP: Compare bad mode vs good mode flamegraphs!         ║"
echo "║  BAD:  BadTokenBudgetManager.consume() = WIDE frame      ║"
echo "║  GOOD: GoodTokenBudgetManager — absent (no lock)         ║"
echo "╚═══════════════════════════════════════════════════════════╝"
echo ""

# -e lock: record Java Monitor Entered events (threads blocking on synchronized)
"$PROFILER" \
  -d "$DURATION" \
  -e lock \
  -f "$OUTPUT" \
  "$PID"

echo ""
echo "═══════════════════════════════════════════════════════════"
echo "  Flamegraph saved: $OUTPUT"
echo "═══════════════════════════════════════════════════════════"
echo ""
echo "HOW TO READ THE LOCK CONTENTION FLAMEGRAPH:"
echo ""
echo "  Frame width = total time threads spent WAITING for that lock."
echo "  (NOT the time the lock was held — only the wait time of OTHER threads)"
echo ""
echo "  In BAD mode, look for:"
echo "    BadTokenBudgetManager.consume()"
echo "    → This will be WIDE — all 20 VU threads queuing for this one lock"
echo "    → The stack above it shows which threads are waiting"
echo "    → The stack below shows who holds the lock"
echo ""
echo "  In GOOD mode:"
echo "    GoodTokenBudgetManager — ABSENT from this flamegraph"
echo "    → AtomicLong.addAndGet() is not a monitor — never appears here"
echo "    → Any remaining lock frames are from framework code (acceptable)"
echo ""
echo "  Other common lock hot spots you may see:"
echo "    - java.util.logging (SLF4J/Logback buffer under high log rate)"
echo "    - sun.nio.ch.ServerSocketChannelImpl (acceptable under load)"
echo "    - java.util.concurrent.locks.ReentrantLock (if pool is bounded)"
echo ""

if command -v open &>/dev/null; then
  open "$OUTPUT"
elif command -v xdg-open &>/dev/null; then
  xdg-open "$OUTPUT"
else
  echo "Open in browser: file://$(pwd)/$OUTPUT"
fi
