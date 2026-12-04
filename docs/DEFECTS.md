# DEFECTS — verification-pass defect log (TURBO)

One row per defect found while bringing the matrix green, grouped by root cause, with the
regression test and the CI run that proves the fix. The catalog merges the UX-overhaul
verification (PR #12) with the TURBO pass. Policy: fail-closed everywhere — a skipped test,
an empty shard, or a 0-evidence pass must fail the cell (defect T11).

| ID | Symptom | Root cause | Fix | Regression / evidence |
|---|---|---|---|---|
| T1 | e2e cells die in ~600 ms with INSTRUMENTATION_FAILED | Runner spec `<pkg>.test/test/runner` had a literal `test/` middle segment; `ComponentName.unflattenFromString` splits at the FIRST `/`, so the class never resolved | Spec = `<testPackage>/<runnerClass>`; preflight `pm list instrumentation` gate added before every instrument call | All e2e cells green: run 47217825816 |
| T2 | Offline e2e boots "Unknown AVD name", job times out at 600 s | `start-emulators.sh` defaults to `AVD_NAME=e2e_api34`; the offline job created `offline_api34` | Each e2e job pins its own `AVD_NAME` (offline/booking/driver/gate5) | Run 45539682110 → green in 47217825816 |
| T3 | Tile-server wait 404s for 60 s then fails | tileserver-gl v4.6.2 bundles only `basic-preview`; the old `/styles/basic/style.json` path never existed, AND `curl -S \| head -1` masked curl's exit code (hollow wait) | Style URL fixed to `basic-preview`; GET with explicit fail-closed + container-log dump on timeout + style-sources sanity parse | Run 45616285742 → green in 47217825816 |
| T4 | Emulator clock set to YEAR 2001 ("Fri Feb 2 06:12:22 UTC 2001"), quote windows born expired | toybox `date -s` does not parse `YYYYMMDD.HHMMSS` (busybox MMDDhhmm semantics garbled it) | Unambiguous `date -s @<epoch>` form + clock assertion + reversal-table re-assert after the `adb root` adbd restart | Run 46761025580 → green in 47217825816 |
| T5 | GATE 5 quote state = `QuoteExpired` on a HEALTHY bridge | Emulator clock drift vs the 90 s ABSOLUTE quote epoch | Clock sync to runner epoch before instrumentation; cell treats countdown OR expired as quote-received and fails with the skew diagnosis otherwise; `mesh_ride_expired` testTag added (product testability) | Runs 46754131872 / 46757287661 → green 47217825816 |
| T6 | mesh-core bridge build dies with truncated toolchain error | Runner default JDK 25.x compiled the bridge; the gradle build needs 17 | `setup-java` temurin 17 pinned in e2e-mesh-gate5 (every android job pins 17) | Run 46745236204 → green 47217825816 |
| T7 | Unmerged-tree text reads return `""` forever: `map_search` typing fails (RequestFocus unreachable), pickup/dropoff/chat-message/driver-status reads empty, e2e-booking + driver-flow + ChatShare time out | Compose merging boundaries do not absorb each other: a test tag on a WRAPPER (SearchPill Surface, AssignRow Row, chat-bubble Surface, driver status Surface) can never expose the inner field/text semantics to unmerged-tree readers; `firstNodeText` sees only the tagged node's own config | All such tags moved ONTO the field/Text nodes (SearchPill `testTag` param → BasicTextField; AssignRow/chat-body/status tags onto their Text). Full audit of all 13 `firstNodeText` tags | Runs 47182459528 / 47184597069 → green 47188662154; UX_STATE rounds 7-9 |
| T8 | `assertIsDisplayed` fails on a composed-but-below-fold node (RiderLaunch settings) | Wrong API on a scrollable ancestor: the signed-out login card pushes `offline_download` under the fold; the pane scrolls but the assert does not | `performScrollTo()` before `assertIsDisplayed()` | Run 47184597069 → green 47188662154 |
| T9 | Board-01 hero headline glyph-clipped behind the status bar | The hero block correctly bleeds to the top edge, but its content column had no status-bar inset | `statusBarsPadding()` inside the hero before content padding | Screenshot inspection (run 47188662154 artifacts) → fixed in 635af2d |
| T10 | Preview APKs shipped with the emulator default API base (10.0.2.2) instead of the tunnel | The bake step referenced an uppercase `$API_URL` that is never set (lowercase var only); no guard | Derive API_URL from the env file, fail the build without `api=`, GATE the shipped dexes on both tunnel URLs | Rounds 99d/99e (cbd41d6, f7e61b4) |
| T11 | Hollow green: "OK (1 test)" ALSO covers an Assume-skip; 0-evidence passes were undebuggable (r81/r91) | `am instrument` OK lines do not distinguish pass from skip; some runs uploaded no evidence at all | Fail-closed policy everywhere: JUnit OK line AND minimum storyboard-png counts per cell; evidence dump runs ALWAYS (logcat even on green) | Run 45616285742 → policy in all cells |
| T12 | Shard lane `OK` gate could pass while a class inside the lane failed | One instrument call per LANE: a failing class prints failures but a later class can still print `OK (n tests)` | Per-class instrument calls (TURBO rule 8): the lane gate now requires OK lines == class count, and per-class wall-clock lands in `class-timings.json` for the LPT rebalance | Introduced with the tuned pipeline; first tuned run proves the gate |

## Not defects (verified non-issues)

- Dark pill above the bottom nav in every CI screenshot = the system gesture-navigation pill,
  present on all emulators, not an app element (checked against board-01..13).
- `booking_pickup=''` in some failure diagnostics = the trip screen has no booking card
  (state-dependent diagnostic, not the T7 wrapper bug).
