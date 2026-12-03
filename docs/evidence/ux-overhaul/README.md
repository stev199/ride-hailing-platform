# ux-overhaul evidence

Design source: docs/design-reference/board-01..13.png (13 mono boards, all viewed).
Branch: ux-overhaul (draft PR #12). Never merged to main from here.

## Before / after
- BEFORE state = commit f7e61b4 (default Material3 theme: rider blue #1565C0 / driver amber,
  default typography, served basic-preview map style). The Pages gallery for the last main
  nightly contains NO screenshots (summary.json absent — verified 2026-12-03), so before
  images are referenced by commit, not pixels.
- AFTER images = storyboard filmstrips from THIS branch's CI emulator runs
  (android-ui rider/driver shards). Fetched from the run artifacts into this folder as
  they land; filenames <test>-<step>.png exactly as the storyboard harness writes them.

## Local sandbox reality (honesty note)
This sandbox has no KVM and reached 100% disk when an AVD was attempted — no local
emulator screenshots exist. All visual proof comes from the repo's own CI emulators
(API-34 google_apis, the same cells the nightly light/dark/AR/font-scale matrix uses).
Variant matrix (dark/RTL/font-1.3/small-phone) runs on nightly; PR runs deliver the
light set. Nothing here was claimed viewed without opening the file.

## Screens landed so far (per commit)
- b7a4f57  design system, map style, nav shell, rider home, login, wallet, driver earnings
- ae476db  booking + trip cards (boards 05/11)
- 27f994e  home search sections (board-03)
- 6e6b8a6  driver cards (board-12)
- 6582c29  offline maps card (board-09)
- 50e8c24  driver wallet tab (D-UX-06 fix) + coverage refresh
