# ride-hailing-platform

A self-hosted ride-hailing platform: two Android apps (rider + driver), an
admin web console, a Kotlin/Ktor backend, an offline Bluetooth mesh (Part C),
OpenStreetMap-derived geo infra, and a CI pipeline with an automated evidence
gallery - no third-party/paid services anywhere (self-hosted constraint).

## Repo layout (as built)

| Path | Purpose |
|------|---------|
| `android/` | Gradle root: `:app-rider`, `:app-driver`, `:core-ui` (theme/i18n en-fr-ar), `:core-data` (Room/FTS, outbox, network, pricing), `:core-map` (MapLibre + booking cards + mesh surfaces), `:core-screens`, `:mesh-android` (BLE transport, consent, diagnostics, gateway codec), `:storyboard` |
| `backend/` | Kotlin/Ktor API: auth (OTP/password, JWT), rides/dispatch, wallet/ledger (double-entry), ratings/reports, chat (self-hosted WS), SOS/safety, support, notifications, analytics, security center, history/receipts, admin RBAC, **mesh-gateway** (Part C Stage 5) |
| `admin-web/` | React/TS admin console: users, verification, live map, trips, fares/promos/wallet, reports, safety, support, security, analytics, **mesh** (gateway-call tables + key revocation) |
| `mesh-core/` | Pure-Kotlin mesh protocol: envelope codec, Ed25519/X25519+ChaCha20 routing, flooding, beacons, gateway relay, simulator (GATE 1-3), bridge (Stage 4/5) |
| `docs/` | Specs (PROJECT/MESH/CI/AUTOPILOT/VISIBILITY), openapi.yaml, THREAT_MODEL, MESH_PROTOCOL / MESH_LIMITS / MESH_RUNBOOK / MESH_DEVICE_TEST_PLAN, guides, evidence |
| `infra/` | docker-compose profiles: geo (tileserver-gl, OSRM, Nominatim), app (backend+admin), test |
| `.github/workflows/` | ci.yml (16 jobs), nightly, release, codeql, dependency-review, live-view, avd-cache |

## One-command stacks

```bash
./infra/fetch-map-data.sh          # small city extract -> tiles + OSRM (Docker)
make up                            # infra + geo stacks
make up-test                       # + app + test stacks (backend, admin, seed)
./scripts/wait-for-health.sh       # block until the backend is healthy
make viewer                        # Test Viewer (live/replay evidence) :7070
make report                        # evidence gallery from /artifacts
make ci-local                      # local pipeline subset (actionlint, gitleaks, spectral)
```

Backend on :8080 (`/health`), admin console on :3000, tiles on :8081,
Test Viewer on :7070. Everything talks to everything over the compose
network only - no external hosts.

## CI and evidence

- **ci.yml** - 16 jobs on every push/PR: lint/static, backend-test
  (PG double-verification), api-contract (schemathesis), admin-web-test,
  mesh-core-sim, android-build -> android-ui rider/driver shards (REAL
  emulators), e2e-cross-actor/booking/driver-flow/offline-maps, security,
  report-publish (gallery -> GitHub Pages), ci-summary (required for merge).
- The gallery lands at `https://<user>.github.io/ride-hailing-platform/runs/<id>/`
  (storyboard filmstrips + videos + JUnit).
- Mesh verification boundary: simulation/emulator-verified only (X-06) -
  see docs/MESH_DEVICE_TEST_PLAN.md before claiming any BLE-radio result.

## The mesh in one paragraph

Riders/driver apps opt in per-toggle (consent-first: everything defaults
OFF). Offline riders discover drivers via DRIVER_BEACON (10 m-grid relative
offsets, rotating IDs), send sealed+origin-signed RIDE_REQUESTs over 1-3
BLE hops to a GATEWAY (an app with internet), which forwards them OPAQUELY
to POST /v1/mesh/gateway; the backend verifies the registered mesh key
(signature/epoch/replay), creates a NORMAL trip through the same services
the online path uses (driver blindness by construction), and returns the
authoritative signed QUOTE the same way. Admin sees only the aggregate
tables (origin channel, gateway, hop path). Details: docs/MESH_PROTOCOL.md,
docs/MESH_LIMITS.md; operations: docs/MESH_RUNBOOK.md; guides:
docs/GUIDE_RIDER.md, docs/GUIDE_DRIVER.md, docs/GUIDE_ADMIN.md.

## Governance

- Branch protection on `main` requires `ci-summary`.
- Release signing exists only as Actions secrets + an encrypted off-repo
  backup. Never commit keystores or tokens.
- BACKLOG.md is the work ledger; STATE.md is the resumption contract;
  DECISIONS.md holds the D-decisions; BLOCKERS.md the open blockers.
- Map/routing data: OpenStreetMap-derived (ODbL attribution required
  wherever tiles/routing are displayed).
