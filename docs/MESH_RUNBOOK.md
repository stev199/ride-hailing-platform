# MESH RUNBOOK (operations)

Audience: the operator running the self-hosted stack. Everything here is
against the backend routes documented in docs/api/openapi.yaml (tags: mesh,
admin) and the admin-web Mesh page.

## Day-0: enable the mesh

1. Deploy the backend (V23 migration applies mesh_origin_keys +
   mesh_gateway_calls automatically - Flyway forward-fix policy).
2. The backend's mesh public keys are served at GET /v1/mesh/keys/backend -
   the apps fetch them (the signed config bundle carries them in a later
   slice). Pin them in your deployment secrets for rotation control.
3. Apps ship with the mesh consent toggles OFF (consent-first). Users opt in
   per app: rider "Use Offline Network"; driver "Accept offline riders" +
   "Relay for other riders" (+ relay-only-while-charging, relay daily cap).

## Key lifecycle

- **Registration**: a rider/driver registers their mesh origin keys while
  ONLINE: POST /v1/mesh/keys {signingKey, sealingKey, epoch} (JWT). The
  request is audited (mesh_key_registered).
- **Rotation**: register a NEWER epoch - older epochs are revoked
  automatically (one-active-per-owner; partial unique index backs it).
- **Revocation**: POST /v1/admin/mesh/keys/{ownerId}/revoke (MESH_ADMIN,
  audited mesh_key_revoked). Every later envelope signed by that owner is
  rejected with signature_or_key_invalid. The apps learn via
  REVOCATION_SYNC distribution (config-bundle integration lands with the
  bundle-key slice).
- **Checking**: GET /v1/admin/mesh/gateway-calls (MESH_READ) - newest first,
  D49 paging; each row: origin channel (mesh:direct | mesh:gateway_relay),
  gateway id, hop count, ordered breadcrumb path, ride id. A missing ride id
  on a row means the leg did not produce a ride (replay/stale/refused - the
  row still records the call attempt... no: ONLY accepted legs are recorded;
  rejections are counted by the replay cache and the gateway's own logs).

## Reading the mesh surface

- Admin-web -> Mesh: the gateway-call table + the expandable breadcrumb path.
  Privacy note on-screen: aggregate counters only - never per-rider data.
- Trip context: every mesh-origin ride IS a normal ride - TripsPage shows the
  full timeline; the origin channel is intentionally NOT on the trip DTO
  (driver blindness), only in mesh_gateway_calls.
- App-side: the rider's offline-ride card (beacons heard, estimate NOT-final
  note, quote countdown, difference note); the driver diagnostics card shows
  aggregate counters + the health badge (MeshHealthRules).

## Troubleshooting

| Symptom | Where to look |
|---|---|
| Rider never gets a quote | Is a GATEWAY in radio range? (GATEWAY_ANNOUNCE beacons); the rider's diagnostics card "Reachable gateways" counter; the admin gateway-calls rows for the msgId |
| signature_or_key_invalid | Key not registered / epoch mismatch / revoked - check mesh_origin_keys for the owner |
| replay spikes | A gateway re-forwarding loops - check the gateway app's own relay dedup; the durable guard holds either way |
| undecodable_payload | The app sealed to a STALE backend key (rotation) - re-fetch /v1/mesh/keys/backend, then re-register if the app identity changed |
| owner_mismatch | The sealed payload's riderId does not match the signing key's owner - usually a shared/unpacked app; treat as abuse signal |
| Degraded badge | RSSI < -90 dBm, spent hop budget, or queue >= 25 - see MESH_LIMITS |

## Incident drill (key compromise)

1. Revoke the owner's keys (admin route) - enforcement is immediate
   (signature checks consult the registry per envelope).
2. Rotate the BACKEND mesh keys if the compromise includes them: new
   MeshBackendIdentity + re-publish via the config bundle; old sealed
   payloads become undecryptable (fail-closed).
3. Review mesh_gateway_calls for the compromised owner's legs; cancel rides
   via the normal TRIPS_WRITE flow if needed.

## Verification boundary

See MESH_DEVICE_TEST_PLAN.md: the mesh is simulation/emulator-verified only
(X-06). No BLE-radio claim is made anywhere.
