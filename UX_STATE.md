# UX_STATE — ux-overhaul resumption contract

Branch: `ux-overhaul` (never push to main). Design source: `docs/design-reference/board-01..13.png`
(rendered from the uploaded "Ride-Hailing App Rider UI Screens.pdf", 13 mono boards, all viewed).
Inventory: `docs/FEATURE_COVERAGE.md` (52 rider + 23 driver capability rows, 10 defects D-UX-01..10,
absent-features list). Token contract: board-13 ("Mono UI kit").

## DONE
- Phase 1 inventory complete (FEATURE_COVERAGE.md committed).
- Design boards extracted + committed to docs/design-reference/.

## NEXT (order)
1. Phase 2: design system in `android/core-ui` (mono tokens, Manrope bundled, typography 44/26/22/17/15/13,
   shapes 32/20/18, dark palette inversion, components) + MapLibre mono style JSON (light+dark) in
   `android/core-map/src/main/assets/` with runtime `__DATA_URL__` substitution from
   `BuildConfig.MAP_DATA_URL` (new build config; keep `MAP_STYLE_URL` untouched for offline region
   downloads + CI gates).
2. Phase 2 checkpoint: restyle rider map home (board-02), before/after screenshots, commit.
3. Phase 3 screen order: auth → home/nav (4 tabs: Ride, Activity, Wallet, Account; driver: Drive,
   Earnings, Account) → search → booking sheet → trip → wallet → activity/history → account →
   offline maps → offline network/mesh → driver (duty, request, trip, earnings) → chat/safety/
   rating/receipt/support/notifications restyles.
4. Phase 4: UI tests per flow (storyboard.step), screenshot matrix (light/dark/ar-RTL/font1.3/
   small+large), docs/evidence/ux-overhaul/, update FEATURE_COVERAGE wired=yes rows, PR.

## RULES REMINDERS
- UI-only changes (ViewModel state-mapping tweaks allowed, noted per commit).
- Never delete/loosen tests; keep tags used by existing tests (tab_home, booking_*, trip_*, mesh_*,
  notif_*, support_*, history_*, contacts_*, wallet_*, login_*, theme_*, lang_*, duty_*, offer_*,
  driver_pin_* …). Existing tags stay stable; new elements get new tags.
- Every screen needs loading/empty/error/offline/stale states from real VM state. No placeholder text.
- Driver request card: identical for every request, never an origin hint (D-cap-22).
- Push needs credentials; commit locally in batches (git remote origin is public-read).

## ENV NOTES
- Emulator: API-34 google_apis x86_64 needed for screenshots (download emulator + system image if
  missing). JAVA: tools/jdk17. Gradle: tools/dl/gradle-8.10.2 (wrapper OK). Backend for UI tests:
  `make up-test` (compose) — screenshots can run without backend except flow tests.

## ROUND 1 RESULT (this session)
- Local builds green: :core-ui :core-map :core-screens :mesh-android :app-rider :app-driver assembleDebug + all module unit tests (build14.log GRADLE-EXIT:0).
- Branch ux-overhaul pushed: commit 222d825 (phase-1 inventory + boards) + b7a4f57 (phase-2/3 batch: design system, map style, nav shell, rider home, login, wallet, driver earnings).
- Local emulator IMPOSSIBLE in this sandbox (disk 100% full even after freeing; no KVM) -> screenshots come from CI emulators (ci.yml android-ui jobs + nightly screenshot cells) and land in the run artifacts + GitHub Pages gallery.
- ENV FIXES that a resumed session must redo if recycled: android.jar + build-tools reinstalled via sdkmanager; gradle-home reset once; mesh-core published to mavenLocal (needed by :mesh-android); local.properties has sdk.dir; init mirror at /home/z/my-project/tools/gradle-init-mirror.gradle now includes mavenLocal(); gradle binary re-seeded from tools/dl (zip deleted after unzip - re-download if needed).
- Build command: cd android && JAVA_HOME=../tools/jdk17 ANDROID_HOME=../tools/android-sdk GRADLE_USER_HOME=/home/z/my-project/tools/gradle-home ../gradle-8.10.2/bin/gradle -I /home/z/my-project/tools/gradle-init-mirror.gradle <tasks>.
- Push with: source /home/z/my-project/tools/env.sh; git push https://x-access-token:$GH_TOKEN@github.com/stev199/ride-hailing-platform.git ux-overhaul

## NEXT STEPS (in order)
1. Watch CI on ux-overhaul (ci.yml 16 jobs; android-build + android-ui rider/driver are the gates for this branch). Fix red runs FIRST if any.
2. Pull CI storyboard screenshots (artifacts ui-rider-0/ui-driver-0 + Pages gallery) -> view -> docs/evidence/ux-overhaul/ (before images: fetch the old gallery from https://stev199.github.io/ride-hailing-platform/latest/).
3. Phase 3 remaining screens, one commit each: BookingCard+TripCard board-05/11 restyle (ride-type cards w/ car icon + Now/Schedule toggle + price block + PIN + status timeline; careful: 1100 lines, tags intact), search full-screen (board-03), driver duty/requests board-12 (countdown from quote.validUntil), account rows board-08, offline maps board-09, offline network board-10, chat/SOS/rating/report/scheduled/active-trips mono passes, HistoryCard -> Activity tab styling.
4. Phase 4: per-flow instrumented tests (storyboard.step), screenshot matrix (light/dark/ar/font1.3), update FEATURE_COVERAGE wired=yes, open PR with gallery.

## ROUND 2 RESULT (session 2, cut off mid-CI)
- Pushed through 7a73b47. CI on 7a73b47 (run id 47117592757): android-build/lint/security GREEN;
  emulator jobs still RED at cutoff.
- FIXED on the way: (1) tests tapping old tab labels -> re-pointed to core_nav_account /
  core_nav_ride / core_nav_drive (a6a04cc); (2) SessionScreen inner verticalScroll crashed
  inside the shell's settings pane (infinite constraints) -> removed (7a73b47).
- REMAINING RED SIGNATURE (next session starts here): BookingInstrumentedTest.searchAndTap
  (BookingInstrumentedTest.kt:139) -> "AssertionError: Failed to perform text input" — the
  mono SearchPill (core-ui MonoComponents.kt) wraps foundation BasicTextField inside a
  Surface+Row with clickable/readOnly paths; performTextInput can't reach the field. Likely
  fix: in SearchPill give the inner BasicTextField its own testTag passthrough (new param,
  e.g. innerTag) and have tests target it, or drop the readOnly wrapper path. Check the
  same pattern in MeshConsent/others (same error in e2e-driver-flow/e2e-mesh-gate5/
  e2e-offline-maps + android-ui shards). NOT a backend issue; android-build green.
- Everything else (coverage wired=yes refresh, evidence README, driver wallet tab) already
  committed. Screenshots still pending first green emulator run; before-images by commit
  f7e61b4 (Pages gallery had none).
- Toolchain repair script: scripts/recover_toolchain.sh (idempotent-ish); init mirror
  tools/gradle-init-mirror.gradle (mavenLocal first). Build cmd in ROUND 1 note.

## ROUND 7 (session 4 — applied after another recycle wiped the local commits)
- Round-6 CI (run 47127551225) green: android-ui-driver, e2e-offline-maps, e2e-cross-actor.
- Round-7 fix re-applied: RiderMapScreen passes testTag="map_search" through the SearchPill
  PARAM (modifier-level tags land on the Surface wrapper, which can never expose
  RequestFocus — merging boundaries do not absorb each other; CI rounds 4-6 lesson).
  Should clear the remaining reds (e2e-booking, android-ui-rider, e2e-mesh-gate5,
  e2e-driver-flow — all flow through map_search).
- Build-verified in the previous session (core-map/app-rider/app-driver assembleDebug).
- After green: pull storyboard PNGs from android-ui artifacts into docs/evidence/ux-overhaul/
  and VIEW them, then Phase 4 (coverage wired=yes, PR).

## ROUND 10 (session 5) — ALL GREEN + evidence viewed + phase 4 done
- run 47188662154 (f8f4101): 7/7 e2e + android-ui jobs GREEN (first all-green of the branch).
  Fixes that got here: 9037a14 (map_search via SearchPill param), 04b3d66 (AssignRow tags on
  Text), a9fd4be (chat bubble + trip_status_driver tags on Text; full audit of all 13
  firstNodeText tags), f8f4101 (RiderLaunch performScrollTo before offline_download assert).
- Evidence: 66 storyboard PNGs extracted into docs/evidence/ux-overhaul/ (ui-rider-0,
  ui-driver-0); 6 screens VIEWED; one defect found (hero headline behind status bar) ->
  fixed in 635af2d with statusBarsPadding.
- Phase 4: FEATURE_COVERAGE refreshed (75 wired=yes, 0 plan; shorthand test names mapped to
  the real instrumented classes; audit note added). PR #12 head = latest; kept DRAFT (merge
  is the user's call). UX_STATE closes here.

## TURBO VERIFICATION PASS (2026-12-04) — pipeline live, UI lanes green, gate5 open
Batch log (all on turbo-ci; each push = full matrix):
- 81ea6d6 batch-1: tuned 17-job pipeline + docs (TEST_BASELINE/DEFECTS/BLOCKERS quarantine).
  Push-event lag caused a dispatch/push concurrency collision (47243093437 cancelled 47242753090) - benign.
- ff5b310 batch-2: T13 (lane CLASS_LIST needs $GITHUB_OUTPUT, not stdout), T14 (UI-lane
  download re-anchored path: android), T15 (report scrub now redacts mesh node keys/bearer/
  passwords; gitleaks gate kept - it BLOCKED 39 credential-shaped strings in run 2, working as intended).
- 3734fdb batch-3: T18 (direct-mode TAPK path = outputs/apk/androidTest - AGP layout; run 47247316782 = 15/21).
- 4da441b batch-4: T16 (Notifications inbox pairing was two-pass racy -> single-scan
  ride-anchored matcher), T17 (booking_pickup scrolled out of the CARD viewport -> performScrollTo).
  Run 47249009175 = 17/18; run 47250970577 (batch-4) = ALL 6 UI LANES GREEN + all e2e except gate5.
- OPEN: e2e-mesh-gate5 red in 47250970577 - "consent toggle did not land in the REAL DataStore"
  (bridge itself ready+healthy; the failure is the consent-first toggle step of Gate5Bridge
  InstrumentedTest). Not yet root-caused - it was GREEN in runs 1-3, so suspect per-class
  process isolation interacting with the consent step, or a flake. NEXT SESSION: pull the
  gate5 log of 47250970577, check the consent step's fresh-process assumption, 3-strike rule applies.
- STILL PENDING: e2e-cross-actor verdict of 47250970577 (was in_progress at cutoff);
  lane rebalance from class-timings.json (the runner now emits real per-class wall-clock);
  live-view dispatch (token via dispatch input, masked - one chat line to the user);
  merge turbo-ci -> main; Pages /runs/<id>/ + /latest/; docs/VERIFICATION_REPORT.md.
NOTE: this UX_STATE commit is LOCAL ONLY (pushing docs now would cancel the in-flight
cross-actor job via the concurrency group). Push it together with the gate5 fix.

## TURBO VERIFICATION PASS continued (2026-12-04, session 2)
- Batch-5 4aa817a: gate5 consent DataStore race (T19 deadline poll) + ui-timings v2 REAL
  per-class wall-clock merged from run 47250970577's green lanes (safety 120s, chatshare 66s,
  meshconsent 64s, riderlaunch 42s, notifications 39s, offline 22s, revocation 21s, driver
  meshconsent 27s, driverlaunch 15s; v1 estimates were 3-5x inflated). LPT split now
  2.0/1.4/1.4/1.4 min rider instrument time. Run 47297112477: android-build red - MeshConsent
  has no meshConsent field (T19 assert message) -> batch-6 e5c0e00 field fix.
- Run 47298538658 (batch-6): ALL 22 TEST CELLS GREEN (gate5 green, all lanes green, all e2e
  green) - only report-publish red: gitleaks 24 post-scrub findings ALL in
  logcat/emulator-5554.log > the 8MB scrub cap (11.5MB per-class logcats; T20). Batch-7
  a258231: scrub cap 200MB for text logs (verified locally: zero findings on the real logcat).
- Live-view: run 47301744313 exposed T21 - the viewer_token dispatch input was echoed RAW in
  the "Run" script block BEFORE ::add-mask:: registered (tunnel dead by then, worthless).
  Batch-8 9eb1828: token ALWAYS generated in-script + masked first; delivery via maintainer-only
  DRAFT release (live-view-draft, asset live-view-urls.txt) + chat line; contents:write scoped
  to this dispatch-only workflow.
- Run 47307912775 (live-view, in flight at cutoff): fixed workflow; when it reaches the
  publish step, fetch the draft asset via authenticated API and send the user the tunnel
  URL + token one-liner; verify 200 with token / 401 without.
- Run 47307891130 (CI batch-8, cut short at cutoff): android-build red on
  :core-map:testDebugUnitTest (unit test, batch-8 touched NO Kotlin - flake or cache issue;
  root-cause next session; consider gradle test retry or re-run first).
- NEXT SESSION ORDER: (1) root-cause/re-run android-build unit test red on 9eb1828; (2) live-view
  draft-asset fetch + user chat line; (3) re-run failed jobs or push for the clean 22/22 verdict;
  (4) merge turbo-ci -> main (Pages deploy /runs/<id>/ + /latest/); (5) docs/VERIFICATION_REPORT.md
  (FEATURE_COVERAGE 75 wired=yes rows -> test -> evidence; DEFECTS T13-T21; deviations).

## Session-2 end state (2026-12-04 ~14:45 UTC, cutoff)
- Merge turbo-ci -> main DONE (main = b2b6d95). Main run 47341734491 = infra-only failures
  (T23: CDN reset killed cross-actor pre-test; rider (1) runner hung past 40-min timeout,
  2nd occurrence, non-reproducing). Cancelled at session end; rerun-failed-jobs PENDING.
- docs/VERIFICATION_REPORT.md written (real IDs, honest unverified list) + DEFECTS T23 row.
- Local main commit: docs report + T23. PUSH it (main) as the first next-session action:
  it triggers a fresh full main CI run incl. the Pages deploy (/runs/<id>/ + /latest/) -
  that run is the clean main verdict; re-run failed jobs if it flakes.
- Live-view verified end-to-end: draft-asset delivery works (T22 fixed), tunnel 200 with
  token / 401 without (T21 fix proven). Pair delivered to user in chat + saved at
  download/turbo-verify/live-view-url.txt (tunnel expires ~30 min after dispatch;
  re-dispatch live-view.yml for a fresh pair - token + asset regenerate automatically).
