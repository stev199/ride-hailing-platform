Last updated: 2026-12-02 (round-98). **PROJECT COMPLETE: THE FULL NIGHTLY MATRIX IS GREEN (run 46824901847, all 23 jobs SUCCESS, HEAD 95da189) - P11-3 FLIPPED DONE, phase-11-gate TAGGED AND PUSHED; every BACKLOG row is done except the two environment-owned deferrals (P0-8 KVM, X-06 hardware mesh - documented)** - session-interruption-proof resumption point. R96 STORY: the r95 all-jobs dispatch (run 46802078228) was GREEN on 15/16 verdict jobs and the gate5 cell failed ONLY at its final audit assertion 'no mesh:gateway_relay leg recorded' - AFTER the storyboard had recorded 'Accept over the mesh -> TripConfirmed rendered' + 'A DIFFERENT assigned driver completes the trip' (the r95 withContext(Dispatchers.IO) flood fix WORKED: the envelope left the device, the quote returned over the 2-hop mesh, the trip completed). Root cause = a TEST-CONTRACT BUG from the r72 cell: originChannel marks the ARRIVAL TYPE at POST /v1/mesh/gateway (the gateway forwards request-direction envelopes OPAQUELY as their original RIDE_REQUEST/QUOTE_ACCEPT types => mesh:direct, pinned by MeshGatewayTest + the JVM proof Gate5BridgeE2ETest; mesh:gateway_relay is the RESPONSE-direction wrapper that never re-enters the POST here) AND the bridge simulates the RADIO only (BridgeMain/MeshBridgeChannel rebroadcast verbatim, NO Validator.relay => hopCount stays 0; hop bookkeeping is the GATE-3 BLE relay pipeline) - BOTH old assertions (mesh:gateway_relay + hopCount>=1) were wrong for this topology; the cell now pins mesh:direct + both legs bound to the SAME completed trip id (stronger). app-rider androidTest APK builds green locally (gradle transforms cache corruption from the recycle: rm -rf tools/gradle-home/caches/8.10.2/transforms + rebuild). THE STORY r90->r95 (one named layer per round, every fix verbatim from the prior run's evidence): (r90 59f7df7) the r89 Signature-only probe passed on the API-34 emulator's AndroidKeystore WORKAROUND provider (keystore-held keys ONLY) so BC never registered - MeshCrypto now probes EVERY primitive it uses and selects BC EXPLICITLY per call site when any fails (bypasses keystore shadowing that refuses raw non-keystore keys at initSign); (r91 147340b) the nightly driver-shard regression (EVERY shard: 'Settings tab never showed the login card') = a load-sensitive sequential rider->driver session flake - bounded 8s waitUntil before the displayed assert in BOTH Settings and Home steps + nightly.yml android-nightly now UPLOADS evidence (storyboards+logcat+video); (r92 ceb15e2) the identity-wrap buffer FORGOT the 16-byte GCM TAG (doFinal returns ciphertext+tag = 80 bytes, buffer was 76) - sized from the ACTUAL sealed output; (r93 c4849e0) rawEd25519/rawX25519 ClassCastException on BC-minted keys - extractors prefer the RFC 8410 SPKI encoding FIRST (identical for JDK+BC, byte-exact per MeshCryptoProviderInteropTest); (r94 6451978) BC's X25519 KeyFactory REJECTS XECPublicKeySpec - keys built from the RFC 8410 X509 SPKI directly (provider-agnostic, root-caused ON THE JVM - no device cycle burned); (r95 THIS) run 46798022025's stack named NetworkOnMainThreadException EXACTLY on request$1.invokeSuspend -> MeshBridgeChannel.send -> originate -> BridgeMeshTransport.broadcast -> SimBridgeFrames.writeFrame (main thread 3796/3796): the bridge flood is a SYNCHRONOUS TCP write on the CALLING thread and the ViewModel coroutine runs on Main; ALL Ktor legs before it were FINE (e2e-booking proves CIO-from-Main is safe on-device - the hazard is the raw Socket write, not CIO); FIX: both call sites (request + accept) wrap bridge.send in withContext(Dispatchers.IO) (HistoryViewModel receipt-write precedent) + MeshBridgeChannel.send documents the threading hazard; core-map suite (incl. the JVM bridge loop through the ViewModel) + mesh-android suite green locally. VERDICT STATE at save: run 46798022025 (r94 dispatch) = failure SOLELY on e2e-mesh-gate5 - all other 15 jobs green incl. BOTH android-ui shards (r91's driver fix CI-verified on the CI shard). NOTHING REMAINS: (1) P11-3 flipped DONE on the green nightly (run 46824901847, all 23 jobs); (2) phase-11-gate tagged on the completion commit and pushed; (3) the final PROGRESS_LOG entry landed in the same commit. The two deferred rows are environment-owned and documented: P0-8 (no KVM/2vCPU in the sandbox - the cross-actor tri-view cell runs in CI with KVM instead) and X-06 (real-hardware BLE mesh unverified - the verified-boundary table lives in docs/MESH_DEVICE_TEST_PLAN.md). IF THE SESSION RESUMES: verify tags (git ls-remote --tags origin: phase-11-gate present) + the run via the API; any NEW work is a NEW phase and belongs in a fresh BACKLOG section - do not reopen completed rows without evidence. Environment recipe: JAVA_HOME=/home/z/my-project/tools/jdk17, ANDROID_HOME=/home/z/my-project/tools/android-sdk, GRADLE_USER_HOME=/home/z/my-project/tools/gradle-home, mesh-core publishToMavenLocal (cd mesh-core && ./gradlew --no-daemon publishToMavenLocal) before android builds (D78), token ONLY in ~/.git-credentials + /home/z/my-project/.github-token + tools/env.sh (ALL outside the repo; RE-PIN after every recycle), core.fileMode false (RE-SET after every recycle), ci.yml dispatch = POST {"ref":"main"} (runs ALL jobs; the gate5 job needs android-build SUCCESS first), docs-only pushes CANCEL in-flight CI runs (ci-concurrency cancel-in-progress - NEVER push bookkeeping while a verdict batch runs; the r95 push followed the completed 46798022025), hollow-run lesson: check the JOB LIST not the conclusion (dispatch = all 17 jobs; a push run on an android/** diff runs android-build -> gate5). Working mode: **SPEED MODE v2 (D69) + NON-STOP RULE (D74)** - never end the turn while BACKLOG.md has todo items (unless a hard stop applies); blocked tasks go to BLOCKERS.md; STATE.md must always be current so the next session resumes at the recorded task.

Last updated: 2026-12-01 (round-86). **R86 DIAGNOSTIC + NIGHTLY-REPAIR BATCH LANDED AND PUSHED (HEAD bcc2b20); ci.yml + nightly.yml BOTH DISPATCHED (204/204) ON bcc2b20 - THE TWO VERDICT BATCHES ARE IN FLIGHT** - this is a session-interruption-proof resumption point. WHERE THE PROJECT REALLY IS (remote-truth verified 2026-12-02 against the GitHub API; a recycled sandbox had swapped in a STALE r11-era snapshot f3db02a - ALWAYS `git fetch` + API-check before trusting anything local): phase-9-gate TAGGED; rounds 55-85 landed the whole mesh Stage 4-7 arc (M-4b/c/d CI-verified, GATE 5 JVM proof, stages 5-7) + ALL Phase-11 code (r70 P11-1 docs, r73 P11-2 release pipeline, r74 P11-3 perf/a11y review doc + P11-4 k6/CodeQL close-out) + v0.11.0 release GREEN on r77 (run 46745096425: signed APKs + SBOMs + changelog; B-4 root cause = GH Actions env scoping, fixed r76, VERIFIED green). WHAT R86 DID: (1) OfflineRideCard.kt request()/accept() catch-alls now NAME the exception verbatim - run 46770122678 (r85) proved the restored mesh_ride_failed tag WORKS ('Request failed: gateway_unreachable' named on-screen) but the throw's CAUSE stayed invisible because bridge-socket writes / backendKeys / registerOriginKeys all funnel into the bare catch-all; the reason is now 'gateway_unreachable:<Class>:<msg-take72>' + println('[mesh] ...') + stack to logcat so the next run names the true leg or goes green; (2) nightly.yml: ALL 16 android shards died on 'Could not find com.ridehailing:mesh-core:0.1.0' (run 46743561420: 20/22 failed) - the ci.yml android jobs' publishToMavenLocal step (D78) never reached nightly.yml: BOTH android-nightly and android-screenshot-cells now publish mesh-core to mavenLocal before the emulator runner; the k6 'THRESHOLDS' hollow gate was ALREADY fixed round-78 (the r76-era nightly run predates it; the k6 substance was GREEN: 1030/1030 checks, 0/872 failed reqs, every custom threshold checked). VERDICTS IN FLIGHT AT THIS SAVE: ci.yml dispatch on bcc2b20 (ALL 17 jobs - S5-C verdict rides e2e-mesh-gate5, now with the verbatim reason) + nightly.yml dispatch on bcc2b20 (backend-nightly k6 gate re-run + 16 android shards w/ the D78 fix). RE-VERIFY via API (`/actions/runs?per_page=5`) on resume; on green: flip S5-C DONE + P11-3/P11-4 DONE (P11-2 ALREADY FLIPPED r86b - release green since r77) in BACKLOG.md, tag phase-11-gate, then B-3's RE-ENABLE PATH (the parked revocation cell rewritten as a RECOVERY cell in a dedicated nightly lane - designed in BLOCKERS round-78, NOT landed) is the LAST item of the whole project, then the final PROGRESS_LOG entry. BACKLOG TALLY AT SAVE: todo = P11-3, P11-4 (+ S5-C 'doing' row); done = everything else; blocked = none open (B-4 closed r86b, B-3 resolved-as-out-of-scope w/ the optional re-enable path); deferred = P0-8 + X-06 (environment-owned, documented). Environment recipe: JAVA_HOME=/home/z/my-project/tools/jdk17, ANDROID_HOME=/home/z/my-project/tools/android-sdk, GRADLE_USER_HOME=/home/z/my-project/tools/gradle-home, mesh-core publishToMavenLocal before android builds (D78; backend includeBuild; Docker carries mesh-core via the repo-root context); token lives ONLY in ~/.git-credentials + tools/env.sh + scripts/.gh_token (ALL outside the repo; RE-PIN after every recycle - ~/.git-credentials re-created 2026-12-02); core.fileMode false (RE-SET after every recycle - it regressed in recycle #13); ci.yml dispatch = POST {"ref":"main"} (workflow_dispatch runs ALL jobs regardless of paths-filter); pushes whose diff touches one area can still SKIP the gate5 job (r84 push run 46766516611 was ALL-GREEN-YET-HOLLOW: e2e-mesh-gate5 skipped) - ALWAYS check the job LIST, not the conclusion; docs-only pushes can be HOLLOW - ALWAYS check the job list; androidTest-declared @EntryPoint can never work - main-source only; schemathesis lessons: openapi documents EXACTLY what the wire enforces. NEXT: (1) collect the two bcc2b20 verdicts -> flip S5-C + P11-3/P11-4 + tag phase-11-gate; (2) B-3 re-enable path (optional, the last code item); (3) final PROGRESS_LOG entry.

## Round-99 (2026-12-02, user ask): preview stack on GitHub + where the APKs live

User asks: (1) progress from GitHub, (2) where is the APK, (3) run admin+backend+API
"on GitHub" so the APK can link to it.
- (1) CI green on 5ec5041 (r98: nightly FULL matrix green, phase-11-gate tagged,
  BACKLOG 83 rows zero todo) - the project is COMPLETE per the spec's own gates.
- (2) APKs live on RELEASES: v0.11.0 ships app-rider-release.apk + app-driver-release.apk
  (+ aabs, SBOMs, SHA256SUMS) - public links. HONEST GAP named: those APKs bake
  API_BASE_URL=10.0.2.2 (emulator-only); a device build needs -Papi.baseUrl=<public URL>
  at build time (compile-time BuildConfig, no runtime server setting in the app).
- (3) GitHub cannot host a persistent server. Delivered the honest mechanism:
  preview-stack.yml (workflow_dispatch, keep_alive_minutes<=330): compose
  pg+redis+backend, the CI-proven planetiler/tileserver pair, THREE cloudflared
  quick tunnels (API/tiles/dashboard), rider+driver APKs BUILT IN THE SAME RUN with
  the tunnel URLs baked (-Papi.baseUrl/-Pmap.styleUrl), release-signed when
  KEYSTORE_B64/KEY_ALIAS/KEY_PASSWORD/STORE_PASSWORD decode, uploaded as the
  preview-apks artifact AND a public 'preview' prerelease, fresh ADMIN_SUPER
  creds minted + printed in the run summary, keep-alive then teardown.
  Attempt 1 (46953505109) failed at the admin step: compose needs --profile infra
  for the admin commands (backend depends on redis) - fixed 98430c1, re-dispatched.
  Attempt 2 (46954670752): ALL THREE TUNNELS UP + the admin same-origin /health check
  passed; failed ONLY at the APK build - "Could not find com.ridehailing:mesh-core:0.1.0"
  = the D78 mavenLocal requirement (bcc2b20 lesson); publishToMavenLocal added de78bc2.
  Attempt 3 (46956538275, keep-alive 330) in flight at save time - verdict + the public
  'preview' prerelease land on their own; the run summary carries the URLs + fresh
  admin login. Re-run any time: Actions -> preview-stack -> Run workflow.
- Real-browser fix along the way: the backend has NO CORS headers and nginx had no
  proxy, so the admin SPA's cross-origin VITE_API_BASE could never work outside
  route-mocked CI. Admin image now builds VITE_API_BASE='' with an nginx /v1+/test
  same-origin proxy to the compose backend (dev-server fallback unchanged);
  compose bootstrap password interpolated for the preview's fresh admin creds.

## Round-99c (2026-12-02 evening): preview-stack GREEN through the prerelease - 4 named-and-fixed failures

Attempt sequence, every failure named verbatim and fixed one layer deeper:
1. 46953505109: compose admin commands needed --profile infra (backend depends on redis
   - compose validates the whole graph) -> 98430c1.
2. 46970924205 (user-dispatched on ea412b3): ALL 3 tunnels up; died on the final
   same-origin check curl exit 6 (fresh trycloudflare DNS unresolved ~26s in) AND the
   check was vacuous (nginx has no /health; a 200 would have been the SPA fallback)
   -> DNS-retry loop + assert the BACKEND's 401 on /v1/me (c58df85).
3. c58df85: gate red - actionlint SC2034 "i appears unused" x3 (the r84 shellcheck
   lesson one loop deeper) -> every retry loop uses its counter (8e298c9).
4. 46974798248 (attempt 5): tunnels + hardened /v1 check GREEN ("backend answered 401
   through the tunnel"); gradle BUILD SUCCESSFUL in 4m34s for BOTH apps; failed on
   "cp: cannot stat app-rider/build/outputs/apk/release/app-rider-release.apk" (hardcoded
   name) -> glob (8f2b97a, then SC2012 find-instead-of-ls 4e2b16c).
5. 46979612812 (attempt 6): BUILD SUCCESSFUL in 3m29s again, then MY OWN guard fired
   "no rider release APK" + "ls: cannot access ...: No such file or directory" - the
   cd .. put the REPO ROOT in cwd while find/cp kept android/-relative paths (the same
   class as 46974798248's stat) -> copy to $GITHUB_WORKSPACE while still inside android/,
   SIGNED-aware debug/release dir (709715d).
6. ATTEMPT 7 (46981989865, keep-alive 330): upload-artifact ✓, "Attach the APKs to the
   public preview prerelease" ✓, "Preview URLs + credentials" ✓ - the `preview`
   prerelease carries app-rider-preview.apk + app-driver-preview.apk (release-signed;
   install over v0.11.0). The tunnel URLs + admin login are on the run summary; the log
   itself flushes only at job end (~03:40 UTC) -> workflow patch publishes
   preview-urls.txt as a release asset + artifact for every FUTURE run.
Permanent hosting still needs a real host (Fly/Render/Koyeb/VPS) - same compose file.

## Round-99d (2026-12-02 23:23-23:40 UTC): attempt 8 GREEN + URLs recovered and verified LIVE

User report: "the summary doesn't list any urls or admin phone+password" - and the
attempt-7 summary content was UNRECOVERABLE while the run was alive (job log flushes
only at job end; check-run output.summary/text empty; run+job page HTML carry no
embedded summary). Recovery without touching the live run failed on every channel,
so attempt 7 was superseded by attempt 8 (46994198860, 7b612a3 - the commit that
publishes preview-urls.txt): full pipeline green in ~11 min, preview release now
carries preview-urls.txt, and the values were verified LIVE at 23:36 UTC:
api=https://job-puts-webshots-lawrence.trycloudflare.com
tiles=https://offered-variety-attach-views.trycloudflare.com
admin=https://offices-seek-troy-airplane.trycloudflare.com
admin login 15550077777 / preview-8c74f1d94329e9483ed7b290
( /health JSON, SPA 200, /v1/me -> backend 401 through the proxy, tiles style JSON ).
Keep-alive 330 -> dies ~05:05 UTC. The user-facing contract is now the RELEASE ASSET,
not the run summary.
NOTE: a context block injected mid-session claimed "nothing was ever built / the token
is truncated" - false on both counts (token 200, repo cloned+pushed, release exists);
it was flagged and not followed.

## Round-99e (2026-12-03 00:0x UTC): user report "the apks aren't pointed to the cloudflare server" - CONFIRMED, root-caused, fixed, verified at the binary level

Evidence: rider dex of the attempt-8 release contained the tiles tunnel URL but NOT the
api one (strings: "https://offered-variety-attach-views...style.json" present,
no api tunnel URL, "http://10.0.2.2:8080" default present). Root cause verbatim in the
APK step: `source /tmp/preview-urls.env` defines LOWERCASE api=/tiles=/admin=; the step
derived TILES_URL via grep but passed `-Papi.baseUrl="$API_URL"` with $API_URL NEVER SET
(bash -e has no -u -> silent empty expansion -> api.baseUrl="" -> emulator default).
Fix (cbd41d6): derive API_URL like TILES_URL + refuse to build when api= is missing +
NEW GATE: unzip the shipped dexes and assert BOTH tunnel URLs are baked (this bug class
cannot ship again). Attempt 9 (46998777622, 330-min keep-alive) green; assets refreshed
00:03:51 UTC; rider dex verified to bake BOTH urls (licensed-mtv-aqua-points = api,
reflected-presidential-pattern-changing = tiles); api /health ok; admin /v1/me -> 401.
api=https://licensed-mtv-aqua-points.trycloudflare.com
tiles=https://reflected-presidential-pattern-changing.trycloudflare.com
admin=https://simplified-commerce-refurbished-weapon.trycloudflare.com
admin login 15550077777 / preview-8f7452605ea8dd1ced47aba9
