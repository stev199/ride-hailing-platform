# Rider guide

## Get in

Open the app, enter your phone (SMS OTP) or email + password, and you are in.
Sign out any time from Settings.

## Finding a ride

1. The Home tab is the map. Search a place (results come from the
   self-hosted geocoder) or tap a recent/saved place - the first tap assigns
   the pickup, the next the drop-off (the chips above the booking card show
   which slot is active).
2. Pick a ride type (Standard/Van/Lux - prices come from the operator's
   signed fare config), add an optional note or promo code, and BOOK.
3. Estimates are server-authoritative; the on-device estimate exists for
   offline and shows a clear NOT-final note.

## While the trip runs

- The trip card shows status, the driver, the pickup PIN (when the operator
  enables it), the live chat, and the share link.
- Cancel from the trip card: a reason list appears (the operator configures
  which reasons are free); the fee window is shown honestly before you
  confirm.
- After completion: rate the driver (1-5 + optional tip), report an issue or
  a lost item.
- SOS opens the safety sheet: your emergency contacts get alerted and the
  operator sees the incident; check-ins are supported too.
- Everything is offline-first: requests queue on the device and drain when
  the network returns; history and receipts are re-downloadable from
  Settings -> History.

## The offline network (Bluetooth mesh)

Settings -> "Offline network (Bluetooth mesh)" -> **Use Offline Network**
(default OFF - nothing runs until you enable it). With it ON and no
internet: the Home card shows nearby drivers heard (a count and map dots),
an estimate marked NOT-final, and "Request over offline network". The final
quote arrives over the mesh with a countdown and an honest note if it
differs from the estimate. Your phone may relay other riders' encrypted
requests only if the operator's build exposes that toggle to riders - relays
never see message contents, and data/battery costs are stated on the card.
See Settings -> Mesh diagnostics for aggregate counters only (never other
people's data).
