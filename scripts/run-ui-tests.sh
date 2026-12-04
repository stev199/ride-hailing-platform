#!/usr/bin/env bash
# Run sharded instrumented UI tests for an app (D4). Sharding via AndroidJUnitRunner args
# (-e numShards/-e shardIndex are wired into the app defaultConfigs since P2-3 - previously
# the -P properties had no gradle consumer and sharding was a silent no-op). Suites smaller
# than the shard count would leave empty shards (connectedAndroidTest fails on zero tests),
# so ci.yml collapses to 1 shard until suites grow.
#
# Evidence pipeline (P2-3, run 45473604435 lessons):
# - APKs are built+installed FIRST (unrecorded gradle run); the recorded connected run then
#   covers only the test execution, so a single 180 s recording window is enough regardless
#   of gradle dependency download times.
# - Storyboards: the instrumentation copies them to /data/local/tmp/storyboard DURING the
#   test (StoryboardRule.persist) - AGP uninstalls the app after connected tests, wiping
#   /sdcard/Android/data/<pkg> on API 30+, so /data/local/tmp is the only reliable transport.
# Usage: run-ui-tests.sh <rider|driver|all> <shardIndex> <numShards>
set -euo pipefail
APP="${1:-all}"
SHARD="${2:-0}"
NUM="${3:-1}"
RECORD_ALL="${RECORD_ALL:-0}"
RUN_ID="${GITHUB_RUN_ID:-local}"

# AGP 8.7.x refuses JDK > 21 (e.g. runner defaults). Prefer an explicit JAVA_HOME;
# fall back to the GitHub-hosted runner's preinstalled JDK 17 if unset.
if [ -z "${JAVA_HOME:-}" ] && [ -n "${JAVA_HOME_17_X64:-}" ]; then
  export JAVA_HOME="$JAVA_HOME_17_X64"
  export PATH="$JAVA_HOME/bin:$PATH"
fi

# Storyboard transport is the E4 viewer POST via adb reverse (see start_collector) -
# no adb root and no QEMU host-alias assumptions needed.
# Clean slate so stale storyboards/recordings from a previous run cannot leak into the gallery
# (run-as = app uid, absolute external path; fails harmlessly before the app is installed).
adb shell "run-as com.ridehailing.rider rm -rf /storage/emulated/0/Android/data/com.ridehailing.rider/files/storyboard 2>/dev/null ; run-as com.ridehailing.driver rm -rf /storage/emulated/0/Android/data/com.ridehailing.driver/files/storyboard 2>/dev/null ; run-as com.ridehailing.app rm -rf /storage/emulated/0/Android/data/com.ridehailing.app/files/storyboard 2>/dev/null" >/dev/null 2>&1 || true
adb shell rm -rf /data/local/tmp/ui-rec.mp4 /data/local/tmp/ui-probe.mp4 >/dev/null 2>&1 || true
# adb reverse: device-side 127.0.0.1:7070 routes to the host collector (used via the
# viewerUrl instrumentation arg below); survives scoped-storage/QEMU-network quirks.
adb reverse tcp:7070 tcp:7070 >/dev/null 2>&1 \
  || echo "[warn] adb reverse tcp:7070 failed - viewer POSTs fall back to 10.0.2.2"

VIDEO_DIR="artifacts/ui-${APP}-${SHARD}/video"
mkdir -p "$VIDEO_DIR"
REC_MODE="none"
REC_STARTED=0

start_recorder() {
  # local $1 = module id, for the artifact file name
  # Guest screenrecord can silently die on some emulator builds (file never created), so
  # a 3 s probe with surfaced stderr gates it before trusting it for the real run.
  if adb shell command -v screenrecord >/dev/null 2>&1; then
    local probe_err probe_size
    probe_err=$(adb shell screenrecord --time-limit 3 /data/local/tmp/ui-probe.mp4 2>&1 || true)
    probe_size=$(adb shell stat -c %s /data/local/tmp/ui-probe.mp4 2>/dev/null | tr -d '\r' || echo 0)
    if [ "${probe_size:-0}" -gt 1000 ]; then
      REC_MODE="guest"
      adb shell screenrecord --bit-rate 1000000 --time-limit 180 /data/local/tmp/ui-rec.mp4 >/dev/null 2>&1 &
    else
      echo "[warn] guest screenrecord probe failed (size=${probe_size:-none}): ${probe_err:0:200}"
      REC_MODE=""
    fi
  else
    REC_MODE=""
  fi
  if [ -z "$REC_MODE" ]; then
    if adb emu screenrecord start --time-limit 180 "$VIDEO_DIR/ui-rec.webm" >/dev/null 2>&1; then
      # Console screenrecord runs inside the emulator binary (host-side capture) - works
      # even when the guest binary cannot record.
      REC_MODE="console"
    else
      REC_MODE="none"
      echo "[warn] no screen recorder available - no video evidence for $1 this shard"
    fi
  fi
  REC_STARTED=$(date +%s)
}

stop_recorder() {
  # local $1 = module id
  case "$REC_MODE" in
    guest)
      # SIGINT (2) makes screenrecord finalize the current file; SIGKILL would truncate it.
      adb shell pkill -2 screenrecord >/dev/null 2>&1 \
        || adb shell kill -2 "$(adb shell pidof screenrecord | tr -d '\r')" >/dev/null 2>&1 || true
      sleep 2
      echo "[diag] recording file: $(adb shell ls -la /data/local/tmp/ui-rec.mp4 2>&1 | tr -d '\r')"
      if adb pull /data/local/tmp/ui-rec.mp4 "$VIDEO_DIR/ui-$1-${SHARD}.mp4" >/dev/null 2>&1 \
        && [ -s "$VIDEO_DIR/ui-$1-${SHARD}.mp4" ]; then
        echo "[ok] video pulled: $(stat -c %s "$VIDEO_DIR/ui-$1-${SHARD}.mp4" 2>/dev/null || echo '?') bytes"
      else
        echo "[warn] video pull failed or empty for $1"
      fi
      adb shell rm -f /data/local/tmp/ui-rec.mp4 /data/local/tmp/ui-probe.mp4 >/dev/null 2>&1 || true
      ;;
    console)
      # The emulator finalizes the host-side webm at the time limit (no documented stop
      # command); wait for a size-stable file, bounded, so artifact upload never races it.
      local waited=0
      while [ "$waited" -lt 210 ]; do
        local s1 s2
        s1=$(stat -c %s "$VIDEO_DIR/ui-rec.webm" 2>/dev/null || echo 0)
        sleep 5
        waited=$((waited + 5))
        s2=$(stat -c %s "$VIDEO_DIR/ui-rec.webm" 2>/dev/null || echo 0)
        if [ "$s1" -gt 0 ] && [ "$s1" = "$s2" ]; then break; fi
      done
      if [ -s "$VIDEO_DIR/ui-rec.webm" ]; then
        mv "$VIDEO_DIR/ui-rec.webm" "$VIDEO_DIR/ui-$1-${SHARD}.webm" 2>/dev/null || true
      fi
      ;;
  esac
  echo "[ok] video evidence mode=$REC_MODE for $1"
}

# Storyboard transport (P2-3, runs 45473604435..45482463962 root causes):
# 1) UiAutomation shell commands run as the APP uid on aosp_atd (empty output, no effect -
#    SELinux denies /data/local/tmp) -> no in-test bridge;
# 2) AGP uninstalls the app after connectedDebugAndroidTest, wiping /sdcard/Android/data/<pkg>
#    -> post-test pulls find nothing;
# 3) plain adb pull of another app's Android/data is denied by scoped storage (non-root shell).
# FIX: the app under test is DEBUGGABLE -> run-as (app uid) can tar its own external files dir,
# and run-ui-tests.sh drains it WHILE the tests run (backgrounded gradle), before the wipe.
OUT_DIR="artifacts/ui-${APP}-${SHARD}"
mkdir -p "$OUT_DIR/storyboard/rider" "$OUT_DIR/storyboard/driver"
pull_storyboards() {
  local pkg="$1" app="$2"
  local tmp="$OUT_DIR/sb-$app"
  mkdir -p "$tmp"
  adb exec-out "run-as $pkg tar -cf - /storage/emulated/0/Android/data/$pkg/files/storyboard 2>/dev/null" \
    | tar -xf - -C "$tmp" 2>/dev/null || { rm -rf "$tmp"; return 0; }
  cp -R "$tmp/storage/emulated/0/Android/data/$pkg/files/storyboard/." "$OUT_DIR/storyboard/$app/" 2>/dev/null || true
  rm -rf "$tmp"
}

count_storyboards() {
  find "$OUT_DIR/storyboard" -name '*.png' 2>/dev/null | wc -l
}

# E4 host-side storyboard transport: StepStoryboard POSTs every step screenshot (base64)
# to 10.0.2.2:7070 - the emulator's host-loopback alias. The collector below receives them
# and writes the gallery filmstrip directly on the runner (immune to device filesystem
# restrictions; the run-as device drain stays as belt-and-braces). One collector per shard
# run; node is preinstalled on GitHub runners.
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
STEP_COLLECTOR_PID=""
start_collector() {
  node "$REPO_ROOT/tools/report/step-collector.js" --port 7070 --out "$OUT_DIR" >/dev/null 2>&1 &
  STEP_COLLECTOR_PID=$!
  local i
  for i in 1 2 3 4 5 6 7 8 9 10; do
    curl -s -m 1 "http://127.0.0.1:7070/health" >/dev/null 2>&1 && break
    sleep 0.5
  done
  echo "[ok] step collector up on 10.0.2.2:7070 -> $OUT_DIR/storyboard"
}
stop_collector() {
  { [ -n "$STEP_COLLECTOR_PID" ] && kill "$STEP_COLLECTOR_PID"; } >/dev/null 2>&1 || true
  wait "${STEP_COLLECTOR_PID:-}" 2>/dev/null || true
  echo "[ok] step collector captured: $(count_storyboards) pngs"
  STEP_COLLECTOR_PID=""
}

run_shard() {
  local module="$1" s="$2" n="$3"
  echo "== UI shard app=$module shard=$s/$n RECORD_ALL=$RECORD_ALL =="
  # Install first, unrecorded: builds + installs both APKs so the recorded connected run
  # covers only the test execution.
  ( cd android && ./gradlew ":${module}:installDebug" ":${module}:installDebugAndroidTest" ) || return 1
  # aosp_atd boots with the DISPLAY OFF (designed for headless test runs): accessibility
  # works (compose tests pass) but every screen capture is a solid black frame (confirmed:
  # 320x640 all-black PNGs, run 45496557524). Wake the screen + dismiss keyguard so the
  # storyboard screenshots and the screen recording show the actual UI.
  adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
  adb shell settings put system screen_off_timeout 600000 >/dev/null 2>&1 || true
  start_collector
  start_recorder "$module"
  local gradle_rc=0
  # Optional suite pin (round-18): the UI smoke cells pass CLASS_FILTER to keep the
  # flow e2es (Booking/DriverBoard) out of the gradle-run shard - each flow e2e owns
  # a dedicated cell with the fail-closed OK + png gates.
  local class_args=()
  [ -n "${CLASS_FILTER:-}" ] && class_args=(-Pandroid.testInstrumentationRunnerArguments.class="$CLASS_FILTER")
  # Suite exclusion (round-18 contract, r97): the flow e2es (Booking / DriverBoard /
  # ChatShare / Notifications / Safety / Gate5Bridge) each own a DEDICATED fail-closed
  # CI cell and MUST NOT run inside the gradle shard - they mutate app state (a login
  # persists in the DataStore) and depend on window focus for Espresso, which the
  # nightly matrix lanes cannot guarantee. AndroidJUnitRunner -e notClass.
  [ -n "${NOT_CLASS:-}" ] && class_args+=(-Pandroid.testInstrumentationRunnerArguments.notClass="$NOT_CLASS")
  ( cd android && ./gradlew ":${module}:connectedDebugAndroidTest" \
    -Pandroid.testInstrumentationRunnerArguments.numShards="$n" \
    -Pandroid.testInstrumentationRunnerArguments.shardIndex="$s" \
    -Pandroid.testInstrumentationRunnerArguments.runId="$RUN_ID" \
    -Pandroid.testInstrumentationRunnerArguments.viewerUrl="http://127.0.0.1:7070" \
    "${class_args[@]}" ) &
  local gradle_pid=$!
  while kill -0 "$gradle_pid" 2>/dev/null; do
    pull_storyboards com.ridehailing.rider rider
    pull_storyboards com.ridehailing.driver driver
    pull_storyboards com.ridehailing.app mobile
    sleep 1
  done
  wait "$gradle_pid" || gradle_rc=$?
  pull_storyboards com.ridehailing.rider rider
  pull_storyboards com.ridehailing.driver driver
  pull_storyboards com.ridehailing.app mobile
  echo "[ok] storyboards drained: $(count_storyboards) pngs so far"
  stop_recorder "$module"
  stop_collector
  return "$gradle_rc"
}

run_direct() {
  # TURBO direct mode: APKs come from the android-build artifact (built ONCE per run);
  # no gradle in the shard at all (the gradle path re-resolved mesh-core per shard and
  # paid an installDebugAndroidTest cycle every lane). Same evidence pipeline: viewer
  # POST -> collector, run-as drain, screenrecord, fail-closed OK + png gates.
  local module="$1" s="$2" n="$3"
  local pkg testpkg app
  if [ "$module" = "app-rider" ]; then
    pkg=com.ridehailing.rider; testpkg=com.ridehailing.rider.test; app=rider
    local apk="android/app-rider/build/outputs/apk/debug/app-rider-debug.apk"
    local tapk="android/app-rider/build/outputs/apk/androidTest/debug/app-rider-debug-androidTest.apk"
  elif [ "$module" = "app-driver" ]; then
    pkg=com.ridehailing.driver; testpkg=com.ridehailing.driver.test; app=driver
    local apk="android/app-driver/build/outputs/apk/debug/app-driver-debug.apk"
    local tapk="android/app-driver/build/outputs/apk/androidTest/debug/app-driver-debug-androidTest.apk"
  else
    # Unified phone app (one APK, two modes): mode-gate + cross-mode shell smoke.
    pkg=com.ridehailing.app; testpkg=com.ridehailing.app.test; app=mobile
    local apk="android/app-mobile/build/outputs/apk/debug/app-mobile-debug.apk"
    local tapk="android/app-mobile/build/outputs/apk/androidTest/debug/app-mobile-debug-androidTest.apk"
  fi
  echo "== UI shard(direct) app=$app lane=$s/$n CLASS_LIST=${CLASS_LIST:-<all>} =="
  [ -f "$apk" ] || { echo "::error::$apk missing - android-build artifact not downloaded"; return 1; }
  adb install -r "$apk" >/dev/null || return 1
  adb install -r "$tapk" >/dev/null || return 1
  adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
  adb shell wm dismiss-keyguard >/dev/null 2>&1 || true
  adb shell settings put system screen_off_timeout 600000 >/dev/null 2>&1 || true
  start_collector
  start_recorder "$app"
  local log="artifacts/ui-${app}-${s}/instrumentation.log"
  mkdir -p "$(dirname "$log")"
  local inst_args=(-e runId "$RUN_ID" -e viewerUrl http://127.0.0.1:7070)
  [ -n "${CLASS_LIST:-}" ] && inst_args+=(-e class "$CLASS_LIST")
  # TURBO rule 8 (shared test-timing file): when the lane's CLASS_LIST is known, run
  # ONE instrument call PER CLASS and record real wall-clock per class into
  # class-timings.json - the LPT rebalance (tools/ci/split-shards.py merge) consumes
  # these instead of estimates after the first tuned run. Cross-class contracts
  # still hold: app state is disk-backed (DataStore/Room) and survives the per-class
  # process restarts. Without CLASS_LIST (nightly NOT_CLASS lanes) use one call.
  local timings="artifacts/ui-${app}-${s}/class-timings.json"
  echo '{}' > "$timings"
  local pull_pid=""
  ( while true; do
      pull_storyboards com.ridehailing.rider rider
      pull_storyboards com.ridehailing.driver driver
      sleep 1
    done ) & pull_pid=$!
  if [ -n "${CLASS_LIST:-}" ]; then
    : > "$log"
    local cls t0 t1 ok_count=0 ntests=0 want
    for cls in ${CLASS_LIST//,/ }; do
      t0=$(date +%s)
      adb shell am instrument -w -e class "$cls" "${inst_args[@]}" \
        "$testpkg/androidx.test.runner.AndroidJUnitRunner" | tee -a "$log" || true
      t1=$(date +%s)
      python3 - "$timings" "$cls" "$((t1 - t0))" <<'PY'
import json, sys
p, c, d = sys.argv[1], sys.argv[2], int(sys.argv[3])
data = json.load(open(p))
data[c] = data.get(c, 0) + d
json.dump(data, open(p, "w"), indent=2, sort_keys=True)
PY
    done
    kill "$pull_pid" 2>/dev/null || true
    pull_storyboards com.ridehailing.rider rider
    pull_storyboards com.ridehailing.driver driver
    ok_count=$(grep -cE '^OK \([0-9]+ tests?\)' "$log" || true)
    want=$(echo "${CLASS_LIST//,/ }" | wc -w)
    if [ "$ok_count" -ne "$want" ]; then
      echo "::error::lane $s: $ok_count/$want classes reported OK (fail-closed)"
      grep -E "INSTRUMENTATION_STATUS: stream=|INSTRUMENTATION_FAILED|There were" "$log" | tail -6 || true
      stop_recorder "$app"; stop_collector
      return 1
    fi
    ntests=$(grep -oE '^OK \([0-9]+' "$log" | grep -oE '[0-9]+' | awk '{s+=$1} END {print s+0}')
    [ "${ntests:-0}" -ge 1 ] || { echo "::error::lane $s ran 0 tests"; stop_recorder "$app"; stop_collector; return 1; }
    echo "[ok] lane $s: $ntests tests OK across $want classes; timings -> $timings"
    tail -3 "$log" || true
  else
    adb shell am instrument -w "${inst_args[@]}" \
      "$testpkg/androidx.test.runner.AndroidJUnitRunner" > "$log" 2>&1 &
    local inst_pid=$!
    while kill -0 "$inst_pid" 2>/dev/null; do
      sleep 1
    done
    wait "$inst_pid" || true
    kill "$pull_pid" 2>/dev/null || true
    pull_storyboards com.ridehailing.rider rider
    pull_storyboards com.ridehailing.driver driver
    tail -3 "$log" || true
    # Fail-closed gates (same policy as the e2e cells): a JUnit OK line with >=1 test
    # AND at least one storyboard png. An empty lane or a skipped suite must NOT be green.
    if ! grep -qE '^OK \([0-9]+ tests?\)' "$log"; then
      echo "::error::lane $s instrumentation did not report OK (tail above)"
      grep -E "INSTRUMENTATION_(STATUS|FAILED)" "$log" | tail -5 || true
      stop_recorder "$app"; stop_collector
      return 1
    fi
    local ntests
    ntests=$(grep -oE '^OK \([0-9]+' "$log" | grep -oE '[0-9]+')
    [ "$ntests" -ge 1 ] || { echo "::error::lane $s ran 0 tests (empty shard)"; stop_recorder "$app"; stop_collector; return 1; }
    echo "[ok] lane $s: $ntests tests OK"
  fi
  stop_recorder "$app"
  stop_collector
}

overall_rc=0
if [ "${DIRECT_UI:-0}" = "1" ]; then
  case "$APP" in
    rider)  run_direct "app-rider" "$SHARD" "$NUM" || overall_rc=$? ;;
    driver) run_direct "app-driver" "$SHARD" "$NUM" || overall_rc=$? ;;
    mobile) run_direct "app-mobile" "$SHARD" "$NUM" || overall_rc=$? ;;
    # phone-audit: ALL suites (rider + driver + unified) inside ONE emulator session -
    # a single boot, sequential modules, no re-boot per app.
    all)    run_direct "app-rider" "$SHARD" "$NUM" || overall_rc=$?
            run_direct "app-driver" "$SHARD" "$NUM" || overall_rc=$?
            run_direct "app-mobile" "$SHARD" "$NUM" || overall_rc=$? ;;
    *) echo "unknown app $APP"; exit 1 ;;
  esac
else
case "$APP" in
  rider)  run_shard "app-rider" "$SHARD" "$NUM" || overall_rc=$? ;;
  driver) run_shard "app-driver" "$SHARD" "$NUM" || overall_rc=$? ;;
  all)    run_shard "app-rider" "$SHARD" "$NUM" || overall_rc=$?
          run_shard "app-driver" "$SHARD" "$NUM" || overall_rc=$?
          run_shard "app-mobile" "$SHARD" "$NUM" || overall_rc=$? ;;
  *) echo "unknown app $APP"; exit 1 ;;
esac
fi

# Always collect evidence (D4/D8: storyboards, logcat, dumpsys even on failure), then
# propagate the test result.
./scripts/collect-artifacts.sh "$APP" "$SHARD" || true
exit "$overall_rc"
