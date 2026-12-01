# SECURITY RUNBOOK (P9-4b)

The security/dependabot follow-up process for this repo: what happens when an
alert fires, who does what, and the honest precedents already set. This is the
operational half of the P9-4 security center (the product half is the admin
SecurityPage over `/v1/admin/security/*`).

## 1. Dependency alerts (Dependabot)

**Triage (same session, never deferred silently):**

1. Read the alert's CVSS + affected package + the exploit REACHABILITY in this
   repo. A critical RCE in a dev-only test runner and a critical XSS in a
   shipped SPA bundle are different incidents; triage says which.
2. Patch or upgrade on the smallest honest surface (bump the direct dependency
   first; only transitive pinning when the direct bump is blocked).
3. Re-run the FULL local gate (tsc, eslint 0-warnings, vitest, vite build /
   gradle suites) - a security bump that breaks the build is not done.
4. Commit with the alert number in the message, push, and let the CI
   `security` job (gitleaks + dependency-review) confirm.

**Precedent (the honest bar):** r45d `2c86151` - dependabot critical #10
(maplibre-gl 5.9.0 XSS sanitizer bypass, patched in 6.4.1) was bumped to
6.20.0 with the LiveMapPage imports migrated to the v6 namespace the same
session it was flagged. Critical = same session, not same week.

**SLA (self-hosted platform, honest scale):**

| Severity | Action |
| --- | --- |
| critical | same working session - bump + gate + push |
| high | next working session |
| medium/low | batch into the nearest maintenance commit |

Dependency-review runs on every PR; nightly re-scans; the `security` CI job
blocks the merge on gitleaks findings (no auto-waivers beyond `.gitleaksignore`
fingerprints for documented test fixtures - see r48d).

## 2. Secret hygiene (the B-2 lesson, pinned)

- GitHub tokens live ONLY in `scripts/.gh_token` (0600, git-ignored) + the
  transient credential helper `scripts/.gh-credentials`. `tools/env.sh` sources
  the file; it NEVER hardcodes the value. `.gitignore` blocks all three paths.
- A token that may have leaked is rotated from the GitHub settings page BEFORE
  any other step; BLOCKERS.md records the rotation (never the value).
- The release keystore is NOT a session artifact: Actions secrets + the
  encrypted off-repo backup are the only sources (P0-9; the sandbox copy dies
  with every recycle by design).

## 3. Application security surfaces (what the product already does)

| Surface | Where | Mechanism |
| --- | --- | --- |
| Login anomalies | admin SecurityPage (`NEW_DEVICE` / `NEW_IP`) | SecurityCenter sightings (V21), first-seen exactly-once |
| Credential stuffing | admin SecurityPage (`FAILED_LOGIN_SPIKE`) | 5 failures / 600 s window per identifier, OPEN-dedup, resolve re-arms |
| GDPR-style export/delete | rider `/v1/privacy/*` + admin fulfill-delete | request queue; fulfillment = REAL deletion (DELETED + sessions revoked + audited), ledger/event-chain retention documented |
| Audit trail | hash-chained event store | every admin mutation audited; PII-minimal payloads |
| Verification docs | P6-1 queue (+ P9-4 re-check follow-ups) | declared doc NAMES only until S-03 (encrypted storage) lands |

Operational loop: the ops admin opens `/security` at least once per working
session on a real deployment, resolves anomalies with an honest resolution
note, and fulfils data-delete requests only after identity verification
outside the app (email/phone round-trip) - the button is intentionally
double-confirmed.

## 4. Known open gaps (recorded, not hidden)

- **S-09 (BACKLOG)**: the platform fee wallets cannot exist in the PG wallet
  schema (`owner_id` is an app_user UUID FK) - fee POSTINGS on PG throw at
  `ensureWallet`. In-memory default path unaffected; fix shape is a V2x
  forward-fix with a reserved system owner.
- **S-03**: encrypted document storage (verification v1 stores declared doc
  names only).
- **S-06**: ntfy/UnifiedPush push adapters (in-app notifications v1 covers the
  render path).

## 5. Incident escalation

Anything that looks like REAL data exposure (PII leak past the RBAC walls, a
bypass in the permission matrix, an auth bypass):

1. Rotate every credential that could be involved (tokens first).
2. Reproduce the finding with a failing test in this repo (B-04: tests are the
   memory) - red before the fix, green after.
3. Fix forward (D33: no down-migrations, no history rewrites); document the
   verdict in DECISIONS.md if a constraint changed.
4. Record the incident in BLOCKERS.md if it blocks work, PROGRESS_LOG.md
   always; the fix lands in the same session when the blast radius is known.
