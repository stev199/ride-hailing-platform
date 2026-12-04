# VERIFICATION_REPORT — TURBO verification pass (ux-overhaul)

Date: 2026-12-04 · Branch lineage: `turbo-ci` → merge `b2b6d95` → `main`
Author: ZCode agent (turbo mode — no human review steps; all verdicts from CI evidence)

## 1. Verdict summary

| Exit criterion | Status | Evidence |
| --- | --- | --- |
| Full 22-cell matrix green on `turbo-ci` | **DONE** | Run [47337130219](https://github.com/stev199/ride-hailing-platform/actions/runs/47337130219) (`b548f1b`): 22/22 success — build, backend, api-contract, admin-web ×2, mesh-core-sim, lint, security, 6 rebalanced UI lanes, e2e-cross-actor, e2e-booking, e2e-driver-flow, e2e-offline-maps, e2e-mesh-gate5, report-publish (gitleaks gate green), ci-summary |
| Lane rebalance from REAL JUnit-class timings | **DONE** | `tools/ci/ui-timings.json` v2 merged from the green lanes' `class-timings.json` (run 47250970577); LPT split 2.0/1.4/1.4/1.4 min rider instrument time (drift 0.6 min); per-class instrument calls with per-class wall-clock capture |
| Live-view (cross-actor scenario, token-gated public tunnel) | **DONE (verified)** | Run 47341655102 on `b2b6d95`: tunnel responded HTTP 200 with token / 401 without; token never appeared in any public log (T21+T22 fixed); URL+token pair delivered out-of-band (chat + `download/turbo-verify/live-view-url.txt`); window is time-boxed (~30 min keep-alive per dispatch) |
| Merge to `main` + Pages `/runs/<run-id>/` + `/latest/` | **PARTIAL — rerun pending** | Merge pushed (main = `b2b6d95`); main run 47341734491 hit two infra failures (T23: CDN connection reset during SDK prep killed cross-actor before any test ran; rider (1) runner hung past its 40-min timeout — second occurrence, non-reproducing). Run cancelled; **rerun-failed-jobs is the single pending step**. Pages deploys on main only, so it publishes as soon as the rerun goes green |
| `docs/VERIFICATION_REPORT.md` | **THIS FILE** | Commits to main together with the rerun's green state |

## 2. Feature coverage mapping

`docs/FEATURE_COVERAGE.md`: **75 capabilities wired=yes**, each mapped to module/ViewModel → API/local source → screen → instrumented test. Coverage enforcement: every wired row is backed by a `storyboard.step()`-based UI test; the 22-cell matrix above is the executable proof. Screenshot evidence: storyboard filmstrips extracted from the green lanes' artifacts into `docs/evidence/ux-overhaul/` (ui-rider-0 / ui-driver-0 artifact dirs), shipped in the report gallery.

Mapping highlights (full table in FEATURE_COVERAGE.md):
- Rider: login (verbatim server errors), booking flow (pickup → fare estimate → ride lifecycle), chat + share, notifications inbox (ride-anchored pairing), safety, offline maps, mesh consent/revocation, settings.
- Driver: board (fail-closed dedicated cell), ride acceptance, driver launch, mesh consent + relay.
- Cross-actor: e2e-cross-actor (rider request → driver accept → chat → offline handoff, MeshRevocationRecovery with the lane-only guard).

## 3. Defect log (TURBO pass, T13–T23)

| ID | One-line summary | Root cause class | Fix | Verified |
| --- | --- | --- | --- | --- |
| T13 | Lanes got `CLASS_LIST=""` despite the split step printing lanes | runner wiring | split output captured properly | first tuned run green lanes |
| T14 | All 6 lanes failed `app-rider-debug.apk missing` 60 ms in | AGP layout change (direct-mode TAPK path) | path fix `outputs/apk/androidTest` | green lanes |
| T15 | report-publish gitleaks gate: 39 findings | gate introduced with scrub pass | redaction regexes | run 47249009175 green |
| T16 | Notifications inbox assert — body must carry ride anchor | test matched list rows pre-refresh | ride-anchored inbox pairing (batch-4) | lanes green |
| T17 | booking_pickup "not displayed" after 3 switch cycles | card below viewport fold | card-viewport scroll | lanes green |
| T19 | gate5: "consent toggle did not land in the REAL DataStore" (green 3/4 runs) | immediate `.first()` read raced the app's own fire-and-forget DataStore write | 5 s deadline poll (pattern already used by MeshRevocationRecovery) | gate5 green in 3 subsequent runs |
| T20 | 24 gitleaks findings AFTER scrub, all in `logcat/emulator-5554.log` | scrub `-size -8M` cap skipped 11.5 MB per-class logcats | cap 200 MB for text logs (json/jsonl stay 8 M); verified locally to zero findings | report-publish green in 2 runs |
| T21 | live-view token appeared ONCE in the public log | GitHub echoes the expanded `run:` script BEFORE in-script `::add-mask::` can register | token always generated in-script + masked first; delivery via maintainer-only DRAFT release; input removed | live-view run 47341655102: zero token occurrences in public logs |
| T22 | No draft asset ever appeared despite a healthy live-view run | MY edit bug: publish step inserted BEFORE the tunnel-capture step that sets `TUNNEL_URL` (guard skipped silently) | step moved after tunnel capture | draft asset present + fetched + verified |
| T23 | Main run: CDN reset killed cross-actor pre-test; rider (1) hung past 40-min timeout (2nd occurrence) | GitHub runner/infra, non-reproducing (same pairing green in the verdict run) | cancel + rerun-failed-jobs (pending) | next session |

## 4. Documented deviations (from TEST_BASELINE.md)

1. **google_apis, not aosp_atd** — ATD renders solid-black screenshots (proven by runs 45498794440/45496557524); pixel evidence is an exit criterion, so ATD is unusable. All other ATD speed levers applied.
2. **Driver = 2 lanes, not 4** — 5 tests / 3 classes; 4 lanes would leave empty shards (split-shards fails closed by design).
3. **No Test Orchestrator / clearPackageData** — the rider shard deliberately shares disk-backed state across classes (RiderLaunch P2-4 contract asserts the signed-in path left by siblings); per-class PROCESS isolation is applied for timing capture without wiping state.
4. **AVD snapshot cache warmed but not restored in CI** — restore conflicts with the runner AVD flow; deferred (BACKLOG P0-8b) rather than destabilizing a green pipeline; cold boot ~90 s.

## 5. Honest list — what is NOT verifiable here

- **Physical-device behaviors**: BLE/NFC mesh transport, real radio loss, battery/charging-gated relay — emulator mesh runs over loopback sockets; the device test plan (MESH_DEVICE_TEST_PLAN.md) is unexecuted.
- **Billing/payments, hardware sensors (GPS accuracy, camera), push FCM** — no real providers in CI; stubs/estimators only.
- **The TURBO live-view window is time-boxed** — the tunnel pair expires ~30 min after each dispatch; a fresh pair is one dispatch away (workflow regenerates token + draft asset automatically).
- **Main's Pages gallery at cutoff** — deploy fires on the rerun going green; until then the latest published state may be from an earlier run.
- **One known flaky unit test**: `SupportViewModelTest > create surfaces a verbatim server error` failed once (run 47307891130) and passed in every other run including the 22/22 verdict — recorded here, not fixed, because it is non-reproducing; if it recurs, it gets the same deadline-poll treatment as T19.

## 6. Run inventory (TURBO pass)

| Run | Commit | Verdict |
| --- | --- | --- |
| 47217825816 | pre-tuning main | baseline (all green, report-publish pre-gate) |
| 47243093437 | T13/T14/T15 | build+lanes red → batch-2 fixes |
| 47249009175 | batch-3 | all green incl. report-publish |
| 47250970577 | batch-4 | 20/22: gate5 red (T19), cross-actor cancelled (infra) |
| 47297112477 | batch-5 | android-build red (T19 assert field name) |
| 47298538658 | batch-6 | 20/22: all test cells green; report-publish red (T20) |
| 47301721372 | batch-7 | 18/20, cross-actor + rider (1) runner deaths |
| 47307891130 | batch-8 | android-build red (flaky unit test, §5) |
| 47337130219 | batch-9 (`b548f1b`) | **22/22 SUCCESS — the pass verdict** |
| 47341734491 | main merge (`b2b6d95`) | 13/19 + infra failures (T23); rerun pending |
| 47341655102 | live-view on `b2b6d95` | SUCCESS; tunnel verified 200/401 |
