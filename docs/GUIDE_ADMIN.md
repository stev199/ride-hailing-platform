# Admin guide

## Sign in

Open the admin console (:3000), sign in with your operator account
(phone/email + password; 2FA where the operator enabled it). What you see
depends on your role: Super Admin (everything), Operations (queues, trips,
mesh, security), Support (reports/safety/support), Finance (money +
analytics), Verifier (documents), Read-only (observe). Permission-denied
surfaces are hidden, and the server re-checks every action.

## Daily surfaces

- **Overview** - live counts; **Live map** - drivers/rides on the map.
- **Users** - search, create, edit, ban/suspend (reason + duration),
  reset password, force logout, wallet credit (Finance) - every mutation is
  audited.
- **Verification** - the driver document queue: approve/reject with a
  reason (the driver sees it verbatim).
- **Trips** - filter rides, open one for the full timeline: events, chat
  transcript, status; platform cancel/refund live here (Operations).
- **Queues**: Reports (lost items/issues), Safety (SOS/check-ins:
  acknowledge -> resolve), Support (tickets with computed SLA timers,
  reply, resolve).
- **Security center** (super/ops) - login anomalies, failed-login spikes,
  document re-checks, GDPR-style export/delete requests (the delete
  fulfillment is REAL and double-confirmed).
- **Analytics** (super/ops/finance/readonly) - rides/revenue/completion
  rates; CSV export.
- **Config center** - login methods, fares (signed bundle), wallet, promos,
  cancellation, scheduling, rider limits - full-replace PATCHes with
  version notice; changes are audited.
- **Mesh** (super/ops) - gateway-call tables: origin channel, gateway id,
  hop path, ride; revoke a mesh identity when a key is compromised.

## The mesh

Offline riders reach the platform through gateway apps over Bluetooth
hops. The Mesh page shows each accepted call (mesh:direct or
mesh:gateway_relay) with the hop path. Revoke keys under Mesh -> Revoke
(owner id from Users) - subsequent envelopes from that owner are rejected.
Operations detail: docs/MESH_RUNBOOK.md; the threat model: THREAT_MODEL.md.

## Evidence and runs

Every CI run publishes an evidence gallery (storyboard screenshots, videos,
JUnit) at `https://<user>.github.io/ride-hailing-platform/runs/<id>/`; the
Test Viewer (:7070) replays them locally. Audit/event integrity is
hash-chained - the Audit tab reads it.
