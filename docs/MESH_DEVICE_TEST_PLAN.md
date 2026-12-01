# MESH DEVICE TEST PLAN (Part C Stage 6)

Status: **WRITTEN, NOT EXECUTED.** The sandbox and CI have no physical Android
devices. Per MESH_SPEC_PROMPT Stage 6 ("If devices are unavailable, say so,
list exactly what is unverified, mark mesh 'simulation/emulator-verified
only'. Do NOT claim BLE verification.") and the recorded X-06 constraint, this
plan is the artifact a device-equipped maintainer executes. Nothing in this
repo claims BLE verification; every BLE-facing claim is bounded to
simulation (mesh-core sim, GATE 1-3) or emulator-with-simulated-transport
(GATE 4 instrumented cells, GATE 5 bridge e2e).

## Hardware matrix (minimum)

| Slot | Device | Role | Android |
|---|---|---|---|
| A | OEM 1 (e.g. Pixel, stock) | offline rider | 14+ |
| B | OEM 2 (e.g. Samsung OneUI) | relay rider | 12-14 |
| C | OEM 3 (e.g. Xiaomi HyperOS) | driver / gateway (internet) | 12+ |

Minimum 3 different OEMs/versions (spec). Record model, OS patch level, and
battery-optimization defaults per device (OEM killers vary).

## Test matrix

1. **Discovery range + RSSI curves** (open air, indoors, in a car):
   BLE scan/advertise duty cycle per BleDutyCyclePolicy; record RSSI at 5/10/
   20/40/80 m per environment; pin the effective range where the -90 dBm
   trust floor (MeshHealthRules.WEAK_RSSI_DBM) holds.
2. **1-, 2-, 3-hop round trips**: rider out of the gateway's radio range;
   force hop counts by distance + relay placement; record flood convergence
   times and the seen-cache dedup behavior on real radios (BleMeshTransport
   one-write-per-fragment over negotiated MTU).
3. **Failover**: switch OFF the relay mid-reply (B's screen off); walk B out
   of range and back; the request must re-route (ReconnectBackoff + 120 s
   give-up cap honored) or fail honestly in the UI.
4. **Screen-off / Doze / OEM killers**: relay with B locked (Doze on);
   whitelist-vs-default battery behavior; foreground-service survival
   (MeshForegroundService type connectedDevice) per OEM task-killer.
5. **Battery drain per hour**: relay ON vs OFF, screen on vs off; 3-hour
   sessions; compare against the Stage 7 budget target.
6. **Permission flows (Android 12+)**: runtime BLUETOOTH_SCAN/CONNECT +
   POST_NOTIFICATIONS prompts; Bluetooth toggled mid-session; location OFF;
   airplane mode WITH Bluetooth ON (the mesh must still work - it is BLE-only).
7. **Concurrency**: 2 riders requesting through one relay simultaneously;
   relay daily cap (ConsentStore.relayDailyCap) enforcement on real traffic.
8. **Security on-air**: BLE sniffer capture (nRF Sniffer / Wireshark) while a
   request crosses the mesh - prove (a) no plaintext identity or payload,
   (b) rotating origin IDs (no stable MAC-derived identity), (c) the sealed
   box fails to open without the backend key, (d) replay of a captured
   envelope is rejected by the backend (msgId replay).

## Evidence format

Store per-scenario: device list, steps, screen recordings, adb logs
(`logcat -s MeshRide MeshTransport`), sniffer PCAPs, battery graphs under
`docs/evidence/mesh-device/<scenario>/`. Every scenario gets a PASS/PARTIAL/
FAIL + the exact unverified remainder.

## Currently VERIFIED (honest boundary)

| Layer | Evidence |
|---|---|
| mesh-core protocol/crypto/routing | RFC KATs, fuzz, bit-flip, 19 sim scenarios (GATE 1-3) |
| Multi-hop over real sockets | StackE2EBridgeTest (P1B-5), GATE 5 bridge e2e |
| Backend gateway (verify/decrypt/booking/quote/accept) | MeshGatewayTest, GATE 5 bridge e2e, api-contract |
| App consent/diagnostics surfaces + permission-revocation stability | GATE 4 instrumented cells (emulator, simulated transport) |
| REAL BLE radio behavior | **NOT VERIFIED - no physical devices** |

## Unverified remainder (explicit list)

- Real BLE scan/advertise behavior at radio range (anything radio-adjacent in
  BleMeshTransport: scan filters, advertiser fallback, GATT server/client
  framing over negotiated MTU on real stacks).
- Real-world duty-cycle battery cost and thermal behavior.
- OEM killer/Doze survival of the foreground relay service.
- On-air secrecy under an actual sniffer (the crypto is RFC-pinned; the
  TRANSPORT framing is not exercised against an eavesdropper).
- Multi-OEM permission-flow variance.

Until executed, the mesh is **simulation/emulator-verified only** (X-06).
