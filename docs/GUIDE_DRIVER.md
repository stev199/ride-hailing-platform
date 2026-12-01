# Driver guide

## Get in and go on duty

Sign in with your operator account (phone OTP or email + password). Your
documents go through the operator's verification queue - submit license +
insurance from Settings -> Verification and wait for the reviewer's verdict
(the reason for a rejection is shown verbatim).

Toggle **Online** on the Home map to start receiving trip requests. The
booking card lists waiting rides nearest-first; ACCEPT claims one (a pickup
PIN appears if the operator requires it), then ARRIVE -> START -> COMPLETE
moves the trip forward.

## On the trip

- Chat with the rider (self-hosted, works offline-first via the outbox).
- The position ping keeps the operator's live map current (the trip card
  warns honestly if a ping fails).
- Cancel with a reason when needed - the fee rules are the operator's.
- Earnings: the Wallet tab shows settlements and payouts; the commission is
  the operator's config and is applied to the ledger, not hidden.

## Ratings, reports, support

- Rate riders after completion; tips settle immediately and commission-free.
- Report problems (or lost items) from the trip card - both sides see the
  outcome in their history.
- Support tickets live in Settings -> Support (the operator answers with
  SLA timers you can see); FAQ + legal texts are there too.

## The offline network (Bluetooth mesh)

Settings -> "Offline network (Bluetooth mesh)" carries three switches, all
OFF by default:

- **Accept offline riders** - answer rider beacons and serve quotes over
  Bluetooth to riders without internet.
- **Relay for other riders** - pass other riders' encrypted envelopes
  through your phone; you never see their contents.
- **Relay only while charging** - the relay pauses on battery.
- The relay cap (per-day) is shown on the card; Mesh diagnostics shows your
  aggregate counters (nodes heard, signal, queue, reachable gateways) and
  the health badge - aggregates only, never per-rider data.

Going online costs battery; the notification says so explicitly when the
relay runs.
