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
