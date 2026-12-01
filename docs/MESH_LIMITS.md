# MESH LIMITS (what the mesh can and cannot do, v1)

Every number here is either pinned by a test (file cited) or explicitly
honest-unverified. Read together with MESH_PROTOCOL.md and
MESH_DEVICE_TEST_PLAN.md (X-06: no physical-device verification exists).

## Protocol budgets

| Limit | Value | Pinned by |
|---|---|---|
| Hop budget (per envelope maxHops) | config-bundle value; relays enforce MIN(origin-stamped, their own config) | Validator.validate |
| TTL | per envelope ttlSec; expired envelopes dropped | Validator.validate |
| Seen-cache dedup | one delivery per (originId, msgId) per node | SeenCache + StackE2EBridgeTest |
| Replay protection (backend) | one request per msgId EVER; stale window 300 s | ReplayCache + UNIQUE(mesh_gateway_calls.msg_id), MeshGatewayService |
| Key epochs | newer registration revokes older; admin revoke kills all | MeshOriginKeyStore, V23 |
| Fragment reassembly cap | hard cap (hostile fragment storms fail closed) | Fragmenter tests |
| Beacon position grid | 10 m quantized offsets | BeaconCodec.BEACON_POSITION_GRID_M |
| Beacon trust floor | best RSSI < -90 dBm -> DEGRADED | MeshHealthRules (GATE 4 cells pin the UI badge) |
| Store-and-forward queue pressure | depth >= 25 -> DEGRADED | MeshHealthRules.QUEUE_DEGRADED_AT |
| Relay daily cap | ConsentStore.relayDailyCap (default 50, 0 = unlimited) | ConsentStoreTest |
| Relay battery gate | relay-only-while-charging (consent surface) | ConsentStoreTest + GATE 4 cells |
| Consent-first | every toggle defaults OFF; the mesh NEVER runs without opt-in | ConsentStoreTest + GATE 4 cells |

## Radio reality (NOT device-verified - X-06)

- Real BLE range is environment-dependent; the sim range (60 m in the GATE 5
  bridge e2e) is a MODEL, not a measurement.
- Duty-cycle windows (BleDutyCyclePolicy HIGH/LOW + battery-aware) are
  policy-pinned; their battery COST is unmeasured until the Stage 6 device
  sessions run.
- OEM task-killer / Doze survival of the relay foreground service is
  unverified.

## What the mesh is FOR (scope honesty)

- Offline riders can DISCOVER drivers and get an authoritative quote via
  1-3 hops + a gateway with internet; booking, wallet and dispatch ride the
  exact online services (no separate mesh state machine).
- The mesh is NOT: a general-purpose chat channel, an anonymous network (the
  backend sees the rider identity inside the sealed payload), or a store for
  per-rider movement history (admin tables carry aggregates only; PRESENCE
  positions are quantized and short-lived).
- Gateway opacity is by construction: relays see envelopes, never payloads.

## Performance posture (Stage 7 budgets, to be measured)

- Beaconing cost target: <= the admin-configured beacon interval; battery
  budget per hour is a Stage 6/7 measurement, not a claim.
- Flood convergence: sub-second per hop in the bridge e2e (jittered
  rebroadcast 20 ms floor); real-radio convergence is unverified.
- The backend gateway is stateless per call (registry + tables live in PG);
  horizontal scaling is safe.
