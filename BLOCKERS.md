# BLOCKERS

Entry format:

```
[date] [phase] [description]
Fix required: <exact fix, e.g. token scope, plan upgrade, permission>
Status: open | resolved
```

## B-1 (2026-11-28, round-34): GitHub PAT revoked mid-round-34 — RESOLVED round-36

[2026-11-28] [round-34 / phase-7 gate] GitHub Personal Access Token REVOKED mid-round-34 (401 Bad credentials on /user and /repo, verified twice). Round-33 commit 78b2602 was PUSHED before revocation (its CI was never dispatched); round-34 commit 627da88 is LOCAL ONLY (unpushed).
Fix required: a fresh PAT, then the UNBLOCK SEQUENCE in order: (1) push 627da88; (2) dispatch ci.yml on the new HEAD; (3) fetch the mesh-core-sim job log of run 46117305495 to close the round-34 flake verdict; (4) if green -> tag phase-7-gate on the green sha; (5) seed BACKLOG Phase 8; (6) dispatch live-view.yml for current-HEAD web-view evidence.
Blocked meanwhile: push 627da88; dispatch ci.yml + live-view.yml on 78b2602/627da88; phase-7-gate tag (only after green CI per the honest-gate rule); Phase 8 seeding push; mesh log fetch.
RESOLUTION (round-36, same day): the revocation was transient — REST auth flapped back mid-round-35 and full API access returned (root cause unresolved; a later pattern emerged where `Authorization: Bearer` 401s while `Authorization: token` and basic auth stay 200 — all automation now uses the token-form header). Unblock sequence executed: (1) 627da88 + bookkeeping d47aa60 PUSHED; (2) ci.yml dispatched; (3) mesh flake verdict CLOSED EMPIRICALLY — mesh-core-sim passed in both the 78b2602 and d47aa60 runs (no log fetch needed); (5) BACKLOG Phase 8 seeded (P8-1..P8-7); (6) live-view.yml dispatched -> run 46133144425 @ 71bebdc SUCCESS (current-HEAD web-view evidence). Gate tag rides the round-36c full run (97ad117) per the honest-gate rule.
Status: resolved (round-36)

## B-2 (2026-11-29, round-43): no GitHub token in the session - round-43 commits local only

[2026-11-29] [round-43 / P8-5 clients] The sandbox recycled into a fresh session with NO GitHub token anywhere: GH_TOKEN/GITHUB_TOKEN unset, no ~/.git-credentials, no ~/.netrc, no gh CLI, remote URL credential-free. The prior session's token (whatever pushed through r42 / 38526a2) died with it. Round-43 commits are LOCAL ONLY: 2d2470e (core-data chat/share/WS), c8bac1d (rider+driver UI), 55cb1de (admin trip detail), c39d41f (e2e cell) + the docs commit.
Fix required: a fresh PAT (repo + workflow scopes). On arrival, in order: (1) verify with GET /user (token-form header); (2) push origin main; (3) dispatch ci.yml on the new HEAD; (4) when green, proceed per the honest-gate rule (phase gate tag when the phase gate criteria are met).
Blocked meanwhile: push + CI dispatch of the round-43 batch; live CI evidence for the chat/share clients.
Workaround used meanwhile: NON-STOP local execution continued (all suites green locally; STATE.md records the exact unblock sequence).
RESOLUTION (round-43, minutes later): the session-local env file tools/env.sh (D43 pattern, sandbox-only, never committed) DOES hold a valid PAT - the unlock_check only probed shell env vars and missed it. Validation via the file (values never printed): /user 200, /repo 200, collaborators/permission=admin. Unblock executed: all 5 round-43 commits + docs pushed (38526a2..3e2a72e), ci.yml dispatched (HTTP 204) on 3e2a72e. Round-44 backend (efe331a) pushed the same way with its own CI dispatch. Lesson recorded: future rounds MUST source tools/env.sh before concluding "no token".
Status: resolved (round-43)

## B-2 CLOSED (2026-11-30, round-45): the user provided a classic PAT

[2026-11-30] [round-45 / P8-6 clients] The user supplied a GitHub classic token (scopes include repo + workflow; verified via GET /user = stev199). Storage: scripts/.gh_token (0600, single file), git credential store (scripts/.gh-credentials), tools/env.sh sources it as GH_TOKEN. Outcomes: (1) push origin main 67363d4..4c3d8d3 OK (r45a admin SafetyPage + r45b android clients); (2) ci.yml dispatched via API (204) - runs 46357696420 (push event) + 46357696661 (workflow_dispatch) on 4c3d8d3; (3) unauthenticated-API rate-limit pain gone (authenticated reads for run status). The P8-6 e2e cell (CI emulator jobs) is UNBLOCKED. Standing rule: token lives ONLY in scripts/.gh_token - env.sh must source it, never hardcode it; if a recycle wipes tools/ but keeps scripts/, the token survives (scripts/ has survived every recycle so far).
Status: closed

## B-3 (2026-12-01, round-66): GATE 4 permission-revocation cell parked

UPDATE (2026-12-01, round-78): ROOT CAUSE ISOLATED FROM PRIMARY EVIDENCE - the
r66 "emulator IMAGE instability" hypothesis was WRONG. Artifact logcat of the
reproduction run 46700615313 (ui-rider-0, emulator-5554.log line ~80700):

    17:29:36.535  ActivityManager: Killing 6681:com.ridehailing.rider/u0a192 (adj 0): permissions revoked

The PLATFORM force-stops the app-under-test when its runtime permissions are
revoked - that is Android's by-design security behavior (a runtime-permission
revocation kills the target app so it cannot keep stale grants), independent
of the pm grant/revoke mechanism (the cell's own log shows UiAutomation
warning the shell pm path is "less robust", but the kill is PackageManager
behavior either way). AndroidJUnitRunner then reports the TARGET process as
crashed ("Test run failed to complete. Instrumentation run failed due to
Process crashed") and ABORTS the remaining shard - the deterministic 5/12
stop in both reproduced runs. NOT an app defect: the consent-first code path
never runs into the kill (the kill precedes any app-level handling); the
final "deletePackageX" kills in the log are AGP's normal post-run uninstall.

Consequences:
1. The cell's survival premise is untestable as written: "the app survives a
   revocation mid-session" contradicts the platform model - the app DOESN'T
   survive it BY DESIGN (the platform kills it).
2. The REAL contracts are already pinned elsewhere: crash-immunity of the
   app's own path (JVM tier, consent-first gates) + consent persistence
   across process death (M-4d activity-recreation cell + the JVM
   MeshStateStore/SnapshotCodec tier).
3. RE-ENABLE PATH (designed, not yet landed): rewrite the cell as a
   RECOVERY cell - revoke, then RELAUNCH via ActivityScenario and assert the
   app comes back healthy (activity RESUMED, consent choice survived in the
   REAL DataStore, no crash loop) - and run it in a DEDICATED lane (nightly,
   am-instrument with a per-test-status gate) because the platform kill still
   ends a shared gradle shard by "Process crashed" run-abort semantics.

RE-ENABLE PATH LANDED (r87/r88): MeshRevocationRecoveryInstrumentedTest
implements exactly this design - TWO cells (consent ON via the REAL toggle +
healthy; fresh relaunch with the permission still revoked, consent SURVIVED
in the REAL DataStore, consent surface interactive = no crash loop) run by
the nightly mesh-revocation-recovery lane as TWO direct am-instrument
invocations with the HOST-SIDE `pm revoke` BETWEEN them (gradle's
connectedDebugAndroidTest uninstalls the app after every run and would wipe
the DataStore, so the lane installs ONCE). r88 added lane-only assume guards
(revocationLane arg) so the shared android-ui-rider shard records the cells
as IGNORED instead of running them without the revoke context, and tightened
the lane gates to reject "ignored" results. CI-VALIDATED: the r88-head run
46780479195 android-ui-rider GREEN with the cells ignored; the lane verdict
rides the nightly dispatch (r87-era cells first, final-form verdict after the
driver-shard regression below is fixed).

## B-3 (2026-12-01, round-66): GATE 4 permission-revocation cell parked

The `pm grant/revoke` cycle destabilizes the CI EMULATOR IMAGE itself: the
instrumentation process crashes in a SUBSEQUENT test after the cell runs
(twice reproduced, runs 46691626561 and 46700615313), even with the
permissions re-granted afterward. The crash is NOT the consent-first code
path (5/6 mesh cells run green; the JVM tier pins the same
crash-immunity contract). The cell is @Ignore'd in
MeshConsentInstrumentedTest pending an isolated root-cause investigation
(local emulator + `adb shell pm revoke` reproduces? API 34 image quirk?).
Fix required: isolate the crash (logcat from the crashing test, a dedicated
single-test shard run), then re-enable the cell.
Status: RESOLVED (r76) - root cause was NOT the secret values: run 46742174985's validation step PASSED ('keystore validated: alias *** opens with STORE_PASSWORD' - the secrets are correct and the alias exists) while the gradle step STILL failed with the empty-alias KeytoolException. ROOT CAUSE = GitHub Actions env scoping: step-scoped env (KEY_ALIAS/STORE_PASSWORD/KEY_PASSWORD declared on the decode step) does NOT persist into the gradle step, so gradle received -Prelease.keystore.alias='' + empty passwords. The r76 fix re-declares the three secrets as env of the gradle step itself; KEYSTORE_FILE rides GITHUB_ENV and persists. Re-verify by re-cutting the v0.11.0 tag.

## B-4 (2026-12-01, round-74): release signing SECRETS mismatch - the signed-release claim is blocked on user-owned secret values

The v0.11.0 release run 46739907613 reached APK packaging (the r73 signing
consumers work) and failed with `KeytoolException: Failed to read key  from
store "...release.keystore": keystore password was incorrect` - note the
EMPTY alias in the message. The four repo secrets (KEYSTORE_B64, KEY_ALIAS,
KEY_PASSWORD, STORE_PASSWORD) all EXIST but at least one is wrong:
STORE_PASSWORD does not open the decoded KEYSTORE_B64, and/or KEY_ALIAS is
empty/does not match a PrivateKeyEntry inside it. THE SECRET VALUES ARE
USER-OWNED - they cannot be read, verified, or fixed from the sandbox
(secrets are write-only by design; only their NAMES are listable).

Fix required (repo owner action): update the four Actions secrets so that
`keytool -list -keystore <(echo $KEYSTORE_B64 | base64 -d) -storepass
$STORE_PASSWORD` succeeds and lists KEY_ALIAS as a PrivateKeyEntry; KEY_PASSWORD
must unlock that key. The r75 pipeline now PRE-VALIDATES exactly this before
the build and fails with a named suspect (empty secret vs store-password
mismatch vs alias-not-found) instead of a packaging stack trace.

Unblocked alternatives already in place: the unsigned path (D7-documented)
produces valid artifacts when KEYSTORE_B64 is removed entirely; the SIGNED
claim waits for the secret fix. Re-verify by pushing any v* tag.
RESOLUTION (r76/r77, verified r86b): the SECRET VALUES were never wrong -
ROOT CAUSE = GitHub Actions env scoping. The decode step's step-scoped env
(KEY_ALIAS/STORE_PASSWORD/KEY_PASSWORD) does NOT persist into the gradle
step, so gradle received empty -Prelease.keystore.* values (hence the EMPTY
alias in the KeytoolException). r76 re-declares the three secrets as env of
the gradle step itself (KEYSTORE_FILE rides GITHUB_ENV). VERIFIED GREEN:
release run 46745096425 on c683811 (r77, v0.11.0 re-tag) - signed APKs built,
apksigner verification passed, SBOMs emitted, artifact download scoped to the
shipped artifacts. No user action required.
Status: closed (r86b - verified by run 46745096425)

## TURBO quarantine log (verification pass, 2026-12-03)

Policy (TURBO): 3 failed fix attempts per issue -> QUARANTINE with a BACKLOG entry and this
BLOCKERS note, then move on. No issue is currently quarantined: every known failure class of
the pre-tuning era is root-caused and fixed with a regression gate (see docs/DEFECTS.md T1-T12).
This section is updated per batch if anything earns a third strike.
Status: empty (no open quarantines)
