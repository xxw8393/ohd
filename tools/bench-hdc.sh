#!/usr/bin/env bash
# Baseline A/B benchmark script for HarmonyOS hdc vs persistent uitest daemon.
# Usage: ./tools/bench-hdc.sh [connect_key] [iterations]
set -euo pipefail

KEY="${1:-}"
N="${2:-20}"
HDC="${OHD_HDC:-hdc}"

if [[ -n "$KEY" ]]; then
  HDC_CMD=("$HDC" -t "$KEY")
else
  HDC_CMD=("$HDC")
fi

TMP_REMOTE="/data/local/tmp/ohd/bench-layout.json"
TMP_LOCAL="$(mktemp -t ohd-bench-layout.XXXXXX.json)"
trap 'rm -f "$TMP_LOCAL"' EXIT

"${HDC_CMD[@]}" shell "mkdir -p /data/local/tmp/ohd" >/dev/null

bench_ms() {
  local label="$1"
  shift
  local times=()
  for ((i = 1; i <= N; i++)); do
    local t0 t1 ms
    t0="$(python3 -c 'import time; print(int(time.perf_counter()*1000))')"
    "$@" >/dev/null 2>&1 || true
    t1="$(python3 -c 'import time; print(int(time.perf_counter()*1000))')"
    ms=$((t1 - t0))
    times+=("$ms")
  done
  python3 - "$label" "${times[@]}" <<'PY'
import sys, statistics
label = sys.argv[1]
vals = sorted(int(x) for x in sys.argv[2:])
p50 = vals[len(vals)//2]
p95 = vals[min(len(vals)-1, int(len(vals)*0.95))]
avg = statistics.mean(vals)
print(f"{label:28s}  n={len(vals):2d}  avg={avg:7.1f} ms  p50={p50:5d} ms  p95={p95:5d} ms  min={vals[0]:5d} ms  max={vals[-1]:5d} ms")
PY
}

echo "== Baseline (cold hdc subprocess) =="
bench_ms "dumpLayout + recv" bash -c "\"${HDC_CMD[*]}\" shell \"/bin/timeout -k 1 25 uitest dumpLayout -p $TMP_REMOTE\" && \"${HDC_CMD[*]}\" file recv \"$TMP_REMOTE\" \"$TMP_LOCAL\""
bench_ms "uiInput click (100,100)" "${HDC_CMD[@]}" shell "uitest uiInput click 100 100"
bench_ms "pidof accessibility" "${HDC_CMD[@]}" shell "pidof accessibility"
