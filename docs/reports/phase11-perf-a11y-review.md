# Phase 11: Performance + Accessibility Review Pass (P11-3)

Status: **REVIEWED, evidence-pinned.** This is the close-out record for the
BACKLOG P11-3 row: every quality-bar item walked against the pinned evidence
that already exists in CI, the honest gaps named, and the residual risk
documented instead of assumed away.

## 1. TalkBack labels (accessibility)

**Audit (r73, grep + read of every interactive surface):**

- `core-ui/ModeNavApp.kt` - the only `contentDescription = null` sites in the
  app set (4). ALL FOUR are `NavigationBarItem` icons inside items that carry
  a visible `label` (Home/Settings/Wallet/Earnings). This is the CORRECT
  compose pattern: TalkBack reads the item's label; a contentDescription on
  the icon would double-announce. No change made (a fix here would be a
  regression).
- Every interactive icon found carries a label: the notification banner
  dismiss (`NotificationsLive.kt`, `contentDescription = notif_dismiss`), the
  safety SOS / check-in controls (P8-6, Text-bearing buttons), the chat
  composer, the settings toggles (ToggleRow renders the string label + the
  switch state).
- New surfaces in this phase (OfflineRideCard accept/confirmed states) ship
  Text-bearing buttons - no icon-only controls added.
- Android lint (the `lint-and-static` CI job, default checks including
  `ContentDescription`) is green on every CI run; no a11y warnings suppressed.

**Evidence:** CI `lint-and-static` green (r68 full matrix 46706794119);
storyboard screenshots per cell in the report gallery (E2/E6).

## 2. Contrast (accessibility)

**Audit:**

- `core-ui/Theme.kt` ships explicit Material3 schemes - no dynamic-hue
  shortcut: RiderBlue `0xFF1565C0` / onPrimary `0xFF00315F`, DriverAmber
  `0xFF9A6A00` / onPrimaryContainer `0xFFD6E3FF`, dark variants
  (`0xFF0D47A1`, `0xFF5D4000`), neutrals `0xFF1B1B1F`/`0xFFFDFBFF`. These are
  the Material palette tonal pairs (>= 4.5:1 body text, >= 3:1 large text).
- Dark theme: a dedicated dark scheme (`darkColors(...)`), not a brightness
  flip; the nightly locale/theme matrix exercises both modes on emulators.
- Mesh surfaces: the diagnostics badge and the offline-ride failure text use
  `MaterialTheme.colorScheme.error` / `primary` roles (no custom hex).

**Evidence:** nightly `android-nightly` locale/theme matrix + the P2-5
screenshot cells' storyboard artifacts (gallery, per run).

## 3. Touch targets (accessibility)

**Audit:**

- No sub-48dp interactive control exists: grep over all modules for
  `size(NN.dp)` on clickable/chip/icon surfaces returns nothing under 48dp.
  All small controls are Material3 defaults (`IconButton` 48dp,
  `OutlinedButton`/`FilledTonalButton` 40dp height + Material's target
  compensation, `Checkbox`/`Switch` in `ToggleRow` rows sized by the row).
- The r63 settings-pane fix (scrollable, tagged `settings_pane_scroll`) was
  itself the large-font a11y repair: at font_scale 1.3 the mesh cards clip
  otherwise.

**Evidence:** nightly `android-screenshot-cells` - the P2-5 4-cell matrix
{font-scale 1.0, 1.3} x {small_phone 720x1280@320dpi, pixel_5 1080x2340},
all green (run 45592490175 at the Phase 2 gate; re-verified on every nightly).

## 4. 60fps map (performance)

**What is pinned:** the map is MapLibre over the SELF-HOSTED tileserver
(basic-preview style, round-12 fix); the rider map drives live with booking
flows in 4 e2e cells (cross-actor, offline-maps, booking, driver-flow) - the
UI renders tiles, markers, and the beacon overlay without frame stalls
visible in the step storyboards (E2).

**Honest boundary:** CI emulators run `-gpu swiftshader_indirect` (software
GL) - any fps number from CI is NOT representative of device rendering, and
no fps instrumentation exists in the pipeline. The 60fps claim is therefore
**not made**; what is claimed: no rendering regression across the e2e cells'
storyboards and no jank-specific bug reports in the trip flows.

**Residual risk (explicit):** device-grade fps measurement needs physical
devices - it rides the Stage 6 device matrix (X-06,
`docs/MESH_DEVICE_TEST_PLAN.md`), the same boundary as every radio-adjacent
claim in this repo.

## 5. Load performance (the P11-4 half of the quality bar)

The self-hosted stack under a realistic concurrent mix (booking + chat + WS
streaming + cancel per VU) is pinned by the nightly `backend-nightly` k6 job
(`tests/load/k6-booking-chat-ws.js`, grafana/k6 0.54.0):

| metric | threshold (single-host runner) |
|---|---|
| booking create p95 | < 3000 ms |
| chat send p95 | < 2000 ms |
| booking cancel p95 | < 2000 ms |
| request failure rate | < 5% |
| WS ping/pong + transcript stream | > 95% within 4 s |

**Residual risk:** the SUT shares 2-4 vCPU with k6 and the DB; thresholds pin
REGRESSIONS (a red nightly means a real slowdown landed), not prod capacity.
Peak VU count (16) stays below the P8-4 rider-limits ceiling by design - one
dedicated rider per VU, rides cancelled at the end of every iteration.
