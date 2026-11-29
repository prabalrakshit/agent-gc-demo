#!/usr/bin/env bash
# download-profiler.sh — Download and install async-profiler.
#
# async-profiler is a sampling profiler for JVM that uses Linux perf_events
# and AsyncGetCallTrace API to provide accurate stack traces for:
#   - CPU usage (hot code paths)
#   - Wall-clock time (including BLOCKED threads — crucial for this demo)
#   - Heap allocation (where objects are created)
#   - Lock contention (which locks are hot)
#
# Linux: the wall, lock and alloc modes used by this demo work without special settings. Only
# CPU mode (-e cpu) needs perf_events: perf_event_paranoid <= 1, root, or cap_perfmon:
#   sudo sysctl kernel.perf_event_paranoid=1
# The profiler must run as the same user as the JVM (or root).
#
# Usage after installation:
#   ./profiler/asprof --version
#   ./scripts/profile-wall.sh 60   # 60-second wall-clock profile
#   ./scripts/profile-lock.sh 60   # 60-second lock contention profile
#   ./profiler/asprof -d 60 -e alloc -f flamegraphs/alloc.html $(jps -l | grep agent-gc-demo | cut -d' ' -f1)

set -euo pipefail

VERSION="3.0"
OS=$(uname -s | tr '[:upper:]' '[:lower:]')
ARCH=$(uname -m)

# Normalize architecture names
if [[ "$ARCH" == "x86_64" ]]; then
  ARCH="x64"
elif [[ "$ARCH" == "aarch64" || "$ARCH" == "arm64" ]]; then
  ARCH="arm64"
fi

# macOS uses 'macos' not 'darwin'
if [[ "$OS" == "darwin" ]]; then
  OS="macos"
fi

FILENAME="async-profiler-${VERSION}-${OS}-${ARCH}.tar.gz"
URL="https://github.com/async-profiler/async-profiler/releases/download/v${VERSION}/${FILENAME}"

echo "Downloading async-profiler ${VERSION} for ${OS}/${ARCH}..."
echo "URL: ${URL}"

mkdir -p profiler

if command -v curl &>/dev/null; then
  curl -L --progress-bar "$URL" -o "profiler/${FILENAME}"
elif command -v wget &>/dev/null; then
  wget --progress=bar:force -O "profiler/${FILENAME}" "$URL"
else
  echo "ERROR: Neither curl nor wget found. Install one and retry."
  exit 1
fi

echo "Extracting..."
tar -xzf "profiler/${FILENAME}" -C profiler --strip-components=1
rm "profiler/${FILENAME}"

# Verify installation
if [[ -f "profiler/asprof" ]]; then
  echo ""
  echo "async-profiler installed successfully!"
  echo "  Binary: ./profiler/asprof"
  echo ""
  ./profiler/asprof --version || true
  echo ""
  echo "Quick test (will fail if no JVM is running — that's OK):"
  echo "  ./profiler/asprof -l"
  echo ""
  echo "Linux users — if you see 'perf_event_open failed':"
  echo "  sudo sysctl kernel.perf_event_paranoid=1"
else
  echo "ERROR: asprof binary not found after extraction."
  echo "Check the GitHub releases page for the correct filename:"
  echo "  https://github.com/async-profiler/async-profiler/releases/tag/v${VERSION}"
  exit 1
fi
