# TEST_BASELINE — tuned CI pipeline (TURBO)

Baseline for the verification pass. The pipeline tuning lives in `.github/workflows/ci.yml`
(TURBO commit) and `scripts/run-ui-tests.sh` (per-class timing capture). Every deviation from
the TURBO directive is listed explicitly with its evidence.

## Triggers and concurrency

- `push` → `[main, turbo-ci]`: the working branch (`turbo-ci`) runs the FULL matrix on every
  push (path filters force-overridden by `github.ref_name == 'turbo-ci'`).
- `pull_request` → `[main]` only: one push never starts duplicate runs.
- `concurrency: ci-<ref>` cancel-in-progress on both workflows.
- `workflow_dispatch` forces the full matrix (component `if`s accept it).

## Job budget (17 concurrent peak, under the free-plan 20)

| Job | Lanes | Peak |
|---|---|---|
| changes | 1 | 1 |
| lint-and-static | 1 | +1 |
| security | 1 | +1 |
| backend-test | 1 | +1 |
| api-contract | 1 | +1 |
| admin-web-test (chromium, firefox) | 2 | +2 |
| mesh-core-sim | 1 | +1 |
| android-build | 1 | +1 |
| android-ui-rider | 4 shards | +4 |
| android-ui-driver | 2 shards | +2 |
| e2e-cross-actor / e2e-offline-maps / e2e-booking / e2e-driver-flow / e2e-mesh-gate5 | 5 | +5 |
| report-publish | 1 | +1 |
| ci-summary | 1 | 1 |

Peak live phases never exceed 17 (UI phase = 4+2+5 = 11 emulator jobs + security/report tails).

## Emulator spec

API 34, google_apis x86_64, pixel_5 profile, `-no-window -gpu swiftshader_indirect -noaudio
-no-boot-anim -no-snapshot-save -cores 2 -memory 3072`, animations off, 2 emulators only in
e2e-cross-actor. APKs via `adb install -r` (build-once artifacts), never rebooted between
tests. Backend stack starts once per job (`make up-test`), seeded once per shard
(`seed-test.sh <shard>`), readiness via `wait-for-health.sh` (health endpoints, no sleeps).

### Documented deviations from the TURBO emulator directive

1. **google_apis, NOT aosp_atd.** ATD images disable the display pipeline: accessibility
   works but screenshots/screenrecord render solid black (runs 45498794440, 45496557524).
   The exit criteria require per-feature pixel evidence (gallery + filmstrips), so ATD is
   unusable here. All other ATD speed levers ARE applied (no-boot-anim, swiftshader, 2 cores,
   no snapshots, animations off).
2. **Driver UI = 2 lanes, not 4.** The driver androidTest suite is 5 tests / 3 classes with
   DriverBoard owning a dedicated fail-closed cell; 4 lanes would leave empty shards and
   `split-shards.py` fails closed on an empty lane by design.
3. **No Test Orchestrator / clearPackageData.** The rider shard deliberately shares
   disk-backed state (DataStore) across classes — the RiderLaunch P2-4 contract asserts the
   signed-in path left by sibling classes and polls with retries. Per-class PROCESS
   isolation is however now applied for timing capture (below) without wiping state.
4. **AVD snapshot cache:** `avd-cache.yml` warms an api34 google_apis snapshot, but CI jobs
   boot fresh (`-no-snapshot-save`): snapshot restore conflicts with the runner's AVD
   creation flow. Wiring the restore in requires the manual `avdmanager` boot refactor of
   the 6 green UI jobs — deferred to BACKLOG (P0-8b), not worth destabilizing a green
   pipeline. System images are preinstalled on the runners, so per-job cold boot is ~90 s.

## Test-timing file and shard balance (TURBO rule 8)

- `tools/ci/ui-timings.json` v1 = per-class ESTIMATES (log-derived, flagged in-file). v2 (TURBO batch 5) = REAL per-class wall-clock merged via `split-shards.py merge` from the `class-timings.json` of the first all-lanes-green run (47250970577). The v1 estimates were inflated 3-5x by shared boot/stack amortization (Safety 360s est vs 120s real); the v2 numbers are instrument-only.
- The tuned runner now executes ONE instrument call PER CLASS when `CLASS_LIST` is known and
  writes real wall-clock per class to `artifacts/ui-<app>-<shard>/class-timings.json`
  (TURBO "JUnit timings" source; `am instrument` does not emit JUnit XML).
- Batch 2 (after the first tuned run): `python3 tools/ci/split-shards.py merge --xml-dir
  <artifacts-dir>` absorbs class-timings.json + any TEST-*.xml, then lanes are re-split LPT
  slowest-first and committed. Storyboard timeline spans alone are NOT used: they cover only
  stepped portions (ChatShare 44.7 s of a ~5 min class) and are an underestimate by design.
- v2 LPT split (4 rider lanes): 2.0 / 1.4 / 1.4 / 1.4 min instrument time (max drift 0.6 min; Safety alone is the 2.0-min single-class floor). Driver (2 lanes): 0.5 / 0.2 min — bounded by suite size, see deviation 2. Lane WALL-clock stays ~4-5 min/job: boot + stack + seed + installs dominate once instrument time drops this low.

## Build-once and caches (TURBO rules 6-7)

- `android-build` builds rider+driver APKs, androidTest APKs, unit tests ONCE; all emulator
  jobs download `android-apks` and `adb install -r`. Gradle build cache + configuration
  cache (CI overrides appended in-job), mesh-core published to mavenLocal first (D78).
- npm cache (package-lock keyed), Playwright browser cache per browser, Docker buildx GHA
  layer cache for the admin image scan (`--cache-from/to=type=gha,mode=max`).
- Report folder is scrubbed (credential-shaped filenames) and gitleaks-gated (`--no-git`)
  BEFORE the Pages/fallback uploads — a secret can never ride the public report out.

## First tuned-run expectations

All 17 jobs on `turbo-ci` tip; prior evidence: pre-tuning full matrix on main was 12/12
runnable jobs green (run 47217825816, sha 646aa6d) with single-lane UI. The tuned run adds
lane parallelism (rider 4, driver 2) + per-class timing capture; expected wall-clock ≈ 25 min
to ci-summary (previously ~24 min with 2 lanes total). Rebalance lands in batch 2 from the
real class timings.
