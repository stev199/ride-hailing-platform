# MESH PROTOCOL (Part C, mesh-core v1)

Normative source: `mesh-core/src/main/kotlin/com/ridehailing/mesh/protocol/`
(the code is the contract; this document narrates it). Everything here is
CI-pinned: RFC 8032 (Ed25519) + RFC 8439 (ChaCha20-Poly1305) KATs, the
fragmentation KAT/bit-flip/fuzz suite, the 19 simulation scenarios, and the
GATE 5 bridge e2e.

## Envelope (big-endian)

```
ver u8 | type u8 | flags u8 | msgId 16B | originId 8B | originEpoch u32 |
destKind u8 | destId 8B (DRIVER_ID / NODE only) | createdAt u32 | ttlSec u16 |
maxHops u8 | payloadLen u16 | payload (payloadLen B) | originSig 64B |
hopCount u8 | breadcrumbs (hopCount x 6B) | hopMac 16B
```

- `originSig` covers everything up to and including the payload
  (`Codec.immutableRegion`) with the origin's Ed25519 identity key. Relays
  touch only the hop section.
- `hopMac` = HMAC-SHA256(linkKey, hopSection) truncated to 16 B - each relay
  re-MACs after appending its breadcrumb (`Validator.relay`).
- Unknown version -> `DecodeResult.UnknownVersion`, never a crash (hostile
  input is a first-class case).

### Message types (u8)

| id | type | direction |
|---|---|---|
| 1 | DRIVER_BEACON | driver -> anyone (see Beacons) |
| 2 | RIDE_REQUEST | rider -> GATEWAY_ANY (sealed to the backend) |
| 3 | REQUEST_ACK | ack |
| 4 | QUOTE | backend -> rider (sealed to the rider) |
| 5 | QUOTE_ACCEPT | rider -> GATEWAY_ANY (sealed to the backend) |
| 6 | QUOTE_DECLINE | rider -> gateway |
| 7 | DRIVER_OFFER | reserved |
| 8 | TRIP_UPDATE | backend -> rider |
| 9 | PRESENCE | rider -> gateway (sealed; aggregate admin layer) |
| 10 | GATEWAY_ANNOUNCE | gateway -> anyone (capabilities + clock hint) |
| 11 | GATEWAY_RELAY | gateway -> rider: response carry |
| 12-15 | ROUTE_REQUEST/REPLY/ERROR, HOP_ACK | unicast routing (Stage 2) |
| 16 | PING | reachability |
| 17 | CONFIG_SYNC | signed config bundle distribution |
| 18 | REVOCATION_SYNC | key revocation distribution |

## Confidentiality and identity

- **E2E**: sealed-box style - ephemeral X25519 + HKDF-SHA256(salt =
  ephemeralPub || recipientPub, info "mesh-e2e-v1") -> ChaCha20-Poly1305.
  The rider seals RIDE_REQUEST/QUOTE_ACCEPT/PRESENCE to the BACKEND's X25519
  key; the backend seals QUOTE/TRIP_UPDATE to the rider's registered X25519
  key. Sender authenticity rides the origin signature (the seal salt binds
  only ephemeral+recipient).
- **Identity**: Ed25519 origin signatures against keys REGISTERED at
  POST /v1/mesh/keys (while online). Rotating originId =
  HMAC(deviceSecret, "mesh-origin-id|epoch")[:8] - never a MAC-derived
  identity. Key epochs: a newer registration revokes older epochs; admin
  revocation (MESH_ADMIN) kills all of the owner's keys.
- **Per-hop**: link-quality/load breadcrumbs ride each hop; the hop MAC
  protects hop-section integrity per link key.

## Fragmentation

Payloads larger than the negotiated link MTU are split by `Fragmenter`
(`flags & FRAGMENT`): each fragment carries (msgId, fragmentIndex,
fragmentCount); the receiver reassembles with a hard cap. BLE transports
write ONE characteristic write per fragment (`GattMtu`: legacy 20-byte floor,
one negotiation retry).

## Beacons

DRIVER_BEACON payload: `rotatingId 8B | latQ i32 | lonQ i32 | rideTypes u8 |
available u8 | keyEpoch u32 | profileLen u16 | profile | shortMac 8B`
(HMAC-SHA256(macKey, body)[:8]). Positions are 10 m-grid QUANTIZED METER
OFFSETS relative to the sender (privacy: relative, not absolute). MAC-invalid
beacons render FLAGGED, never silently trusted (GATE 1 charter).

## Gateway relay

- Forward: gateways accept RIDE_REQUEST / QUOTE_ACCEPT / PRESENCE destined
  GATEWAY_ANY and forward the ORIGINAL envelope bytes opaquely
  (`GatewayLink`) with their 8-byte gatewayId for accounting. A gateway never
  decrypts and never learns identity.
- Response: the backend's QUOTE/TRIP_UPDATE envelope rides inside
  GATEWAY_RELAY: `innerLen u16 | inner envelope bytes | gwTag 8B`
  (gwTag = HMAC-SHA256(gatewayId, inner)[:8]). The gateway re-injects
  verbatim; the rider unwraps with the gateway's originId.
- Backend rejections answer `200 {status:"rejected", error}` (the gateway
  maps to `GatewayResponse.Rejected`); a missing/malformed BODY is 400.

## Backend mesh-gateway contract

POST /v1/mesh/gateway {gatewayId, envelope(base64)}:
1. decode -> type dispatch (RIDE_REQUEST / QUOTE_ACCEPT; a GATEWAY_RELAY
   wrapper is unwrapped under its HMAC tag first);
2. origin signature vs the REGISTERED key at the envelope's epoch + the
   msgId replay cache (in-memory + UNIQUE(msg_id) durable);
3. open the sealed payload -> parse -> owner binding (payload.riderId ==
   key.ownerId);
4. RIDE_REQUEST: create a NORMAL trip through the same RideService the
   online path uses (driver blindness by construction), sign the
   authoritative quote, return the QUOTE envelope;
   QUOTE_ACCEPT: ownership + REQUESTED-status check, audit
   `mesh_quote_accepted`, return TRIP_UPDATE.
Every accepted leg lands in the admin-only `mesh_gateway_calls` table
(origin channel, gateway id, hop count, breadcrumb path).

## Driver blindness

No origin field exists anywhere in the driver/rider-facing DTOs; the mesh
booking rides the same internal service, so payload shapes are identical by
construction (pinned: MeshGatewayTest field-set equality). Timing
normalization ([MeshTimingPolicy]) is pure and takes NO origin parameter.
Driver tokens hold an EMPTY permission set - the mesh admin tables are 403 by
the RBAC matrix.
