#!/usr/bin/env bash
# apply-fix.sh — Switch the RUNNING app from the baseline to the tuned configuration. No restart.
#
# What changes (see DemoSettings.tunedPreset()):
#   memory-mode          UNBOUNDED -> WINDOW    keep and re-send only the last 6 messages
#   window-messages      6                      (tool results count as messages, so this is about one turn)
#   session-ttl-seconds  0 -> 120               evict idle sessions
#   budget-mode          SYNCHRONIZED -> ATOMIC lock-free token budget
#   max-tool-result-kb   0 -> 8                 cap each tool result
#
# On top of the preset this script lowers the TTL so a live demo recovers quickly: sessions that
# were already leaked are only freed once they have been idle for the TTL.
#
# Usage:
#   ./scripts/apply-fix.sh          # tuned preset, TTL 15s
#   ./scripts/apply-fix.sh 120      # tuned preset, TTL 120s (the preset value)
#   BASE_URL=http://host:8080 ./scripts/apply-fix.sh
#
# Go back to the baseline (leaked sessions stay until restart):
#   curl -X POST $BASE_URL/api/settings/preset/baseline

set -euo pipefail

BASE_URL=${BASE_URL:-http://localhost:8080}
TTL=${1:-15}

curl -fsS -X POST "$BASE_URL/api/settings/preset/tuned" > /dev/null
curl -fsS -X PUT "$BASE_URL/api/settings" \
  -H 'Content-Type: application/json' \
  -d "{\"sessionTtlSeconds\":$TTL}"
echo ""
echo "Applied tuned preset (session TTL ${TTL}s). Watch: curl -s $BASE_URL/api/stats"
