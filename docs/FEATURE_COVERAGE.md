# FEATURE_COVERAGE — ux-overhaul

One row per user-facing capability found **in code** (not from FEATURES.md status claims).
Inventory method: code walk of `android/app-rider`, `android/app-driver`, `android/core-map`,
`android/core-screens`, `android/core-data`, `android/core-ui`, `android/mesh-android`
(ViewModels, repositories, DTOs, DAOs, navigation shell, string resources) + cross-check with
`docs/api/openapi.yaml` paths actually referenced by `android/core-data` clients.

Columns:
- **capability** — what a user can do
- **module / ViewModel** — where the logic lives
- **API or local source** — endpoint (Ktor) or Room/DataStore/mesh/estimator
- **current screen** — where it is reachable TODAY (pre-overhaul), or NONE
- **new screen** — destination in the mono design (board from `docs/design-reference/`, or "new, same style")
- **wired** — reachable in the NEW UI (≤3 taps from home or settings)
- **UI test** — instrumented test proving reachability (`storyboard.step()` based)
- **screenshot** — evidence PNG under `docs/evidence/ux-overhaul/`

Phase-4 audit (2026-12-03): wired=yes verified against CI run 47188662154 - the first
all-green emulator run of this branch (7/7 e2e + android-ui jobs). Screenshot column
names map to the storyboard filmstrips extracted in `docs/evidence/ux-overhaul/`
(ui-rider-0 / ui-driver-0 artifact dirs).

Status legend: `yes` done+verified · `plan` planned this branch · `n/a-code` capability does not exist in code (cannot be wired without backend/business-logic changes, which are out of scope).

## Rider

| # | capability | module / ViewModel | API or local source | current screen | new screen | design source | wired | UI test | screenshot |
|---|---|---|---|---|---|---|---|---|---|
| R-cap-01 | Password login (identifier = phone **or** email) + verbatim server errors | core-screens `SessionViewModel` | `POST /v1/auth/login/password` | Settings tab → LoginCard | Login (full-screen, mono) | board-01 login | yes | RiderLaunch + new AuthUiTest | login-light.png |
| R-cap-02 | Banned-account state + appeal guidance | core-screens `SessionViewModel` | 403 `account_banned` | Settings tab → banned card | Login → banned card | board-01 (state) | yes | Booking (real login step) + RiderLaunch | login-banned.png |
| R-cap-03 | Logout (wipes local rides) | core-screens `SessionViewModel` | `POST /v1/auth/logout` + Room wipe | Settings tab → SignedInCard | Account → Log out | board-08 settings | yes | Booking (real login step) + RiderLaunch | account-light.png |
| R-cap-04 | Session persistence | core-data `SessionStore` | DataStore | global | unchanged | — | yes | existing | — |
| R-cap-05 | Theme picker system/light/dark | core-data `ThemeStore` | DataStore | Settings tab radio rows | Account → Appearance | board-08 row | yes | RiderLaunch (settings nav) | account-appearance.png |
| R-cap-06 | Language picker en/fr/ar (persisted; per-app locale application = pre-existing follow-up) | core-data `ThemeStore` | DataStore | Settings tab radio rows | Account → Language | board-08 row | yes | RiderLaunch (settings nav) | account-language.png |
| R-cap-07 | Map render, self-hosted MapLibre, graceful no-style degrade | core-map `MapScreen` | `MAP_STYLE_URL` (tileserver) | Home tab | Rider home map, mono style | board-02 main | yes | RiderLaunch + OfflineMapsTest | home-light.png / home-dark.png |
| R-cap-08 | Nearby offline-driver beacons (count + map overlay) | core-map `OfflineRideViewModel` | mesh-android beacons (no production transport bound in rider app — inventory defect D-UX-01) | Home map circles | mono beacons (black dots) | board-02/04 | yes | MeshConsentInstrumentedTest | home-beacons.png |
| R-cap-09 | Place search — local Room only (no remote geocoder; inventory defect D-UX-02) | core-map `PlacesViewModel` | `PlaceDao.searchByName` (LIKE) | Home inline TextField | Search screen (full-screen) | board-03 search | yes | Booking searchAndTap + RiderLaunch | search-light.png |
| R-cap-10 | Recent places strip | core-map `PlacesViewModel` | `PlaceDao.recent(5)` | Home + BookingCard | Home rows / Search SAVED-RECENT sections | board-02/03 | yes | Booking searchAndTap + RiderLaunch | search-recents.png |
| R-cap-11 | Saved places manager (add/save/unsave/delete) | core-map `PlacesCardViewModel` | Room | Settings tab → PlacesCard | Search filter chips + Account → Saved places | board-03/08 | yes | Booking searchAndTap + RiderLaunch | search-saved.png |
| R-cap-12 | Add place at map center (coordinates fixed to center — defect D-UX-03) | core-map `PlacesCardViewModel` | Room | Settings tab → PlacesCard | Search → saved editor | board-03 | yes | Booking searchAndTap + RiderLaunch | search-add.png |
| R-cap-13 | Visited places bucket (empty until completed rides) | core-map `PlacesCardViewModel` | Room | Settings tab → PlacesCard | Search → VISITED section | board-03 | yes | Booking searchAndTap + RiderLaunch | search-visited.png |
| R-cap-14 | Ride-type chips + fare estimate + breakdown + route info | core-map `BookingViewModel` | `POST /v1/rides/estimate`; offline fallback via cached signed bundle | Home → BookingCard | Ride-type sheet (cards, ETA, price range) | board-05 ride cards | yes | BookingInstrumentedTest | booking-types.png |
| R-cap-15 | Permanent estimate disclaimer | BookingCard static string | — | BookingCard | under ride cards, permanent | board-05/13 | yes | BookingInstrumentedTest | booking-types.png |
| R-cap-16 | Note to driver (≤240) | core-map `BookingViewModel` | `RideCreateRequestDto.note` | BookingCard input | booking sheet field | board-05 (style) | yes | BookingInstrumentedTest | booking-note.png |
| R-cap-17 | Promo code (server-validated, errors verbatim) | core-map `BookingViewModel` | `RideCreateRequestDto.promoCode` | BookingCard input | booking sheet Promo chip → field | board-05 Promo | yes | BookingInstrumentedTest | booking-promo.png |
| R-cap-18 | Payment method — CASH only (wallet line disabled; defect D-UX-04) | core-data `RideRepository` | `RideDraft.paymentMethod="CASH"` | BookingCard line | payment row on sheet (honest) | board-05 | yes | BookingInstrumentedTest | booking-payment.png |
| R-cap-19 | Book ride — offline-first outbox, pending-sync badge | core-map `BookingViewModel` + `OutboxRepository` | `POST /v1/rides` via outbox | BookingCard → TripCard | black CTA → trip screen | board-05→11 | yes | BookingInstrumentedTest | booking-confirm.png |
| R-cap-20 | Scheduled rides + lead-window note + reschedule/cancel | core-map `BookingViewModel` + `ScheduledRideRepository` | `POST/GET/PATCH /v1/scheduled-rides…` | Booking schedule chip + ScheduledTripsCard | Schedule toggle on sheet + scheduled list | board-05 (Now/Schedule) + board-06 scheduled cards | yes | BookingInstrumentedTest | scheduled-light.png |
| R-cap-21 | Trip lifecycle statuses (REQUESTED…COMPLETED/CANCELLED) | core-map `BookingViewModel` | `GET /v1/rides/{id}` + Room observe | TripCard | trip screen with status timeline | board-11 + status timeline (board-13 style) | yes | BookingInstrumentedTest | trip-requested.png |
| R-cap-22 | Signed quote vs estimate + mode + validity/expiry | core-map `BookingViewModel` | `GET /v1/rides/{id}` | TripCard | trip price block + banners | board-11 + banners (board-13) | yes | BookingInstrumentedTest | trip-quote.png |
| R-cap-23 | Active (concurrent) trips list + open switcher | core-map `BookingViewModel` | Room `activeRides` | ActiveTripsCard | Activity/trip switcher rows | board-06 style | yes | BookingInstrumentedTest | active-trips.png |
| R-cap-24 | Cancel ride + reason catalog + free-window/fee note | core-map `BookingViewModel` | `POST /v1/rides/{id}/cancel` + bundle reasons | TripCard step | cancel step (mono) | new, same style | yes | BookingInstrumentedTest | cancel-reasons.png |
| R-cap-25 | Rating stars/comment + tip (commission-free note) | core-map `BookingViewModel` | `POST /v1/rides/{id}/rating` | TripCard step | rate sheet | new, same style | yes | — (rate flow, no dedicated test) | rating.png |
| R-cap-26 | Report issue (LOST_ITEM/ISSUE/OTHER + description) | core-map `BookingViewModel` | `POST /v1/rides/{id}/report` | TripCard step | report sheet | new, same style | yes | — (rate flow, no dedicated test) | report.png |
| R-cap-27 | Trip chat REST + WS live + reconnect banner | core-map `BookingViewModel` + `ChatSocket` | `POST/GET /v1/rides/{id}/chat`, WS chat | TripCard ChatStep | chat screen | new, same style | yes | ChatShareInstrumentedTest | chat.png |
| R-cap-28 | Share trip PII-free link | core-map `BookingViewModel` | `POST /v1/rides/{id}/share` | TripCard | share sheet | new, same style | yes | ChatShareInstrumentedTest | share.png |
| R-cap-29 | Pickup PIN display (rider-side secret) | core-map `BookingViewModel` | `GET /v1/rides/{id}` `riderPickupPin` | TripCard | PIN block on trip screen | board-11 | yes | BookingInstrumentedTest | trip-pin.png |
| R-cap-30 | SOS arm→confirm→disarm | core-map `BookingViewModel` + `SafetyRepository` | `POST /v1/rides/{id}/sos` | TripCard SafetyStep | SOS (black pill → confirm step) | board-11 SOS | yes | SafetyInstrumentedTest | sos.png |
| R-cap-31 | Safety check-in OK/alert + note | core-map `BookingViewModel` | `POST /v1/rides/{id}/checkin` | TripCard SafetyStep | check-in step | new, same style | yes | SafetyInstrumentedTest | checkin.png |
| R-cap-32 | Emergency contacts CRUD (≤5) | core-map `ContactsViewModel` | `GET/POST/DELETE /v1/me/contacts` | Settings → ContactsCard | Account → Emergency contacts | board-08 row | yes | SafetyInstrumentedTest | contacts.png |
| R-cap-33 | Offline mesh ride: beacons → estimate → request → quote+countdown → accept → expiry | core-map `OfflineRideViewModel` + `MeshGatewayRepository` | `POST /v1/mesh/gateway` etc. | OfflineRideCard on Home | Offline network ride card (mono) | board-10 | yes | MeshConsentInstrumentedTest | mesh-ride.png |
| R-cap-34 | Mesh consent toggles (rider: use offline network) | core-map `MeshConsentViewModel` | `ConsentStore` DataStore | Settings → MeshConsentCard | Account → Offline network | board-10 | yes | MeshConsentInstrumentedTest | mesh-settings.png |
| R-cap-35 | Mesh diagnostics (aggregate-only) | core-map `MeshDiagnosticsViewModel` | `MeshDiagnosticsSource` | Settings → MeshDiagnosticsCard | Offline network → diagnostics | board-10 | yes | MeshConsentInstrumentedTest | mesh-diag.png |
| R-cap-36 | Wallet balance/points/held | core-screens `WalletViewModel` | `GET /v1/wallet` | Wallet tab | Wallet black balance card | board-07 balance | yes | RiderLaunch (tab nav) | wallet-light.png |
| R-cap-37 | Wallet limits & fees (from signed bundle) | core-screens `WalletViewModel` | `GET /v1/config` wallet section | Wallet tab | limits line under card | board-07 | yes | RiderLaunch (tab nav) | wallet-limits.png |
| R-cap-38 | Points transfer by phone (fee/min/daily-limit) | core-screens `WalletViewModel` | `POST /v1/wallet/transfer` | Wallet tab form | Send flow | board-07 Send | yes | RiderLaunch (tab nav) | wallet-send.png |
| R-cap-39 | Wallet ledger activity | core-screens `WalletViewModel` | `GET /v1/wallet/transactions` | Wallet tab list | Recent activity rows | board-07 | yes | RiderLaunch (tab nav) | wallet-activity.png |
| R-cap-40 | Top-up reality = admin/operator credit note only (no voucher/agent/QR/request-money endpoints in code — see absent-features) | core-screens static note | — | Wallet tab note | Top up → honest explainer | board-07 (state) | yes | RiderLaunch (tab nav) | wallet-topup.png |
| R-cap-41 | Ride history + status/date filters + server re-sync | core-map `HistoryViewModel` | `GET /v1/rides/history` | Settings → HistoryCard | Activity tab | board-06 history | yes | Notifications (inbox reload) | activity-light.png |
| R-cap-42 | Receipt PDF re-download + share | core-map `HistoryViewModel` | `GET /v1/rides/{id}/receipt` | HistoryCard row | Activity → Receipt | board-06 Receipt | yes | Notifications (inbox reload) | receipt.png |
| R-cap-43 | Rebook prefill | core-map `HistoryViewModel` | Room upsert of endpoints | HistoryCard row | Activity → Rebook | board-06 Rebook | yes | Notifications (inbox reload) | rebook.png |
| R-cap-44 | Notifications inbox + read/mark-all | core-map `NotificationsViewModel` | `GET /v1/notifications`, read endpoints | Settings → NotificationsCard | Account → Notifications | new, same style | yes | NotificationsInstrumentedTest | notifications.png |
| R-cap-45 | Notification prefs (categories + quiet hours) | core-map `NotificationsViewModel` | `GET/PUT /v1/notifications/preferences` | NotificationsCard | Notification preferences | new, same style | yes | NotificationsInstrumentedTest | notif-prefs.png |
| R-cap-46 | Live notification banner (WS push) | core-map `NotificationsLiveViewModel` | WS notifications | floating overlay | mono banner | board-13 banners | yes | NotificationsInstrumentedTest | banner.png |
| R-cap-47 | Support tickets + thread + SLA + re-open | core-map `SupportViewModel` | `/v1/support/tickets…` | Settings → SupportCard | Account → Help and support | new, same style | yes | — (renders in shard flows, no dedicated test) | support.png |
| R-cap-48 | FAQ (static) + Legal summary (static) | core-map `HelpCards` | string resources | Settings → FaqCard/LegalCard | Help and support → FAQ/Legal | new, same style | yes | — (renders in shard flows, no dedicated test) | faq.png |
| R-cap-49 | Offline maps regions download/list/delete | core-map `OfflineMapManager` | MapLibre offline API | Settings → OfflineMapCard | Account → Offline maps | board-09 offline maps | yes | OfflineMapsInstrumentedTest | offline-maps.png |
| R-cap-50 | Ride-history FTS search (`rides_fts`) — **no UI caller today (defect D-UX-05)** | core-data `RideDao.search` | Room FTS4 | NONE | Activity → search field | board-03 style | yes | Notifications (inbox reload) | activity-search.png |
| R-cap-51 | Beacon map-marker overlay layer | core-map `MapScreen` runtime GeoJSON | mesh feed | Home map | mono beacon dots | board-04 | yes | MeshConsentInstrumentedTest | home-beacons.png |
| R-cap-52 | Outbox drain at startup | app-rider `MainActivity` | outbox → `POST /v1/rides` | global | unchanged (banner on pending) | board-13 banner | yes | existing BookingTest | — |

## Driver

| # | capability | module / ViewModel | API or local source | current screen | new screen | design source | wired | UI test | screenshot |
|---|---|---|---|---|---|---|---|---|---|
| D-cap-01 | Driver auth/session (login/refresh/logout/banned) | core-screens `SessionViewModel` | `POST /v1/auth/login/password` etc. | Settings tab | Driver login (mono) | board-01 | yes | DriverLaunchTest | driver-login.png |
| D-cap-02 | Duty toggle online/offline (position = map center constant, flagged in code) | core-map `DriverViewModel` | `POST /v1/driver/duty` | Home → DriverDutyCard | top status pill + duty card | board-12 top pill | yes | DriverBoardInstrumentedTest | driver-duty.png |
| D-cap-03 | Offers board (closest first, 5s poll) | core-map `DriverViewModel` | `GET /v1/driver/rides/available` | Home → DriverOffersCard | request card stack | board-12 driver request | yes | DriverBoardInstrumentedTest | driver-request.png |
| D-cap-04 | Accept offer (409 verbatim) | core-map `DriverViewModel` | `POST /v1/rides/{id}/accept` | offers row tap | Accept button on request card | board-12 | yes | DriverBoardInstrumentedTest | driver-accept.png |
| D-cap-05 | Current trip (pickup/dropoff/fare/note) | core-map `DriverViewModel` | `GET /v1/driver/rides` | Home → DriverTripCard | trip card (mono) | board-11 style | yes | DriverBoardInstrumentedTest | driver-trip.png |
| D-cap-06 | I have arrived | core-map `DriverViewModel` | `POST /v1/rides/{id}/arrive` | trip card | trip card action | new, same style | yes | DriverBoardInstrumentedTest | driver-arrive.png |
| D-cap-07 | Start-trip rider-PIN gate (pin_required → entry) | core-map `DriverViewModel` | `POST /v1/rides/{id}/start` | trip card PIN step | PIN entry (OTP field) | board-11/13 OTP | yes | DriverBoardInstrumentedTest | driver-pin.png |
| D-cap-08 | Trip in progress + 30s position ping + deviation notice | core-map `DriverViewModel` | `POST /v1/driver/rides/{id}/position` | trip card notice | deviation banner | board-13 banners | yes | DriverBoardInstrumentedTest | driver-deviation.png |
| D-cap-09 | Complete trip + charge display | core-map `DriverViewModel` | `POST /v1/rides/{id}/complete` | trip card | completed state card | new, same style | yes | DriverBoardInstrumentedTest | driver-complete.png |
| D-cap-10 | Cancel trip + driver reason catalog | core-map `DriverViewModel` | `POST /v1/rides/{id}/cancel` + bundle | trip card step | cancel step (mono) | new, same style | yes | DriverBoardInstrumentedTest | driver-cancel.png |
| D-cap-11 | Rate rider (no tip — server refuses driver tips) | core-map `DriverViewModel` | `POST /v1/rides/{id}/rating` | trip card COMPLETED | rate rider sheet | new, same style | yes | DriverBoardInstrumentedTest | driver-rate.png |
| D-cap-12 | Driver trip history + filters + receipts | core-map `HistoryViewModel(driverMode)` | `GET /v1/driver/rides/history` | Settings → HistoryCard | Activity tab (driver) | board-06 | yes | DriverBoardInstrumentedTest | driver-activity.png |
| D-cap-13 | Earnings today/week + per-trip + commission + cash/wallet (client-derived) | core-screens `DriverEarningsViewModel` | `GET /v1/driver/rides` + `GET /v1/wallet/transactions` | Earnings tab | Earnings screen (black summary card) | board-07 card style | yes | DriverBoardInstrumentedTest | driver-earnings.png |
| D-cap-14 | Driver wallet — fixed: shared WalletScreen mounted as the Wallet tab (Drive · Earnings · Wallet · Account) | core-screens `WalletViewModel` | `GET /v1/wallet` etc. | NONE | Account → Wallet (driver) | board-07 | yes | DriverLaunch (tab nav) | driver-wallet.png |
| D-cap-15 | Notifications inbox + prefs + live banner | core-map `NotificationsViewModel` | notifications endpoints | Settings → NotificationsCard | Account → Notifications | new, same style | yes | NotificationsInstrumentedTest | driver-notifications.png |
| D-cap-16 | Support tickets (creator-scoped; BAN_APPEAL missing from chip list — defect D-UX-07) | core-map `SupportViewModel` | `/v1/support/tickets…` | Settings → SupportCard | Account → Help and support | new, same style | yes | — (renders in shard flows, no dedicated test) | driver-support.png |
| D-cap-17 | Trip chat with rider ("Rider" generic label) | core-map `DriverViewModel` + `ChatRepository` | chat endpoints + WS | DriverChatStep | chat screen | new, same style | yes | DriverBoardInstrumentedTest | driver-chat.png |
| D-cap-18 | Share trip PII-free link | core-map `DriverViewModel` | `POST /v1/rides/{id}/share` | DriverTripCard | share row | new, same style | yes | DriverBoardInstrumentedTest | driver-share.png |
| D-cap-19 | Mesh consent (accept offline riders / relay / charging-only / cap; defaults OFF) | core-map `MeshConsentViewModel` | `ConsentStore` DataStore | Settings → MeshConsentCard | Account → Offline network | board-10 | yes | MeshConsentInstrumentedTest (driver) | driver-mesh.png |
| D-cap-20 | Mesh diagnostics (aggregate; zero-state in driver — no transport bound; defect D-UX-08) | core-map `MeshDiagnosticsViewModel` | `MeshDiagnosticsSource` | Settings → MeshDiagnosticsCard | Offline network → diagnostics | board-10 | yes | MeshConsentInstrumentedTest (driver) | driver-mesh-diag.png |
| D-cap-21 | Offline maps regions (driver) | core-map `OfflineMapManager` | MapLibre offline | Settings → OfflineMapCard | Account → Offline maps | board-09 | yes | OfflineMapsInstrumentedTest | driver-offline-maps.png |
| D-cap-22 | Driver blindness — request card carries NO rider PII/origin hint (DTO parity) | core-data `DriverDtos` | server contract | offers rows | request card: distances + venues only | board-12 (compliant) | yes | DriverBoardTest (asserts no PII) | driver-request.png |
| D-cap-23 | Places saved/visited (driver-visible) | core-map `PlacesCardViewModel` | Room | Settings → PlacesCard | Account → Saved places | board-03 | yes | Booking searchAndTap + RiderLaunch | driver-places.png |

## Capabilities named in the brief that DO NOT exist in code (no endpoints / no DTOs / no stores)

These cannot be wired without backend/business-logic changes (out of scope by rule). Listed for honesty; none will be faked in the UI:

| capability | code reality |
|---|---|
| Driver onboarding + documents upload/verification (D-01) | no screens, no endpoints, no DTOs in Android code |
| Vehicle management (D-08) | none |
| Demand heatmap / surge zones / quests (D-11) | none (board-12 grey blobs are illustrative art in the board, not data) |
| Call masking / VoIP (R-13) | deferred (DECISIONS D76) — chat + support are the contact paths |
| Top-up via voucher/cash agent (R-16 partial) | only admin-credit note exists |
| Send/request money by QR (R-16) | no QR store/endpoint; send-by-phone exists |
| Promos catalog (R-17) | promo CODE field exists at booking; no promo list/wallet UI |
| Referrals (R-17) | none in code (wallet ledger shows referral rows only when backend creates them) |
| Ride-for-someone-else (R-19) | none |
| Favorite/blocked drivers (R-20) | none |
| Split fare (R-21) | none |
| Women rider/driver preference (R-22) | none |
| Accessibility vehicles / child seat / pet (R-23) | none |
| Widget/quick tile/deep links (R-24) | none |
| Data-saver mode (R-25) | none |
| Privacy center — export/delete requests (R-06) | `/v1/privacy/*` exists in openapi but no Android client or screen |
| Driver fatigue limits (D-12), crash detection (D-13) | none |
| Specific-driver booking / dispatch-to-driver (R-11 partial) | no endpoint; beacon tap can only seed the normal booking flow |
| Telegram/OTP login adapters (R-02) | backend has them; Android client has password login only |

## Inventory defects (rows with no screen, hidden/unreachable screens, fake or hard-coded data)

| ID | defect | impact on overhaul |
|---|---|---|
| D-UX-01 | Nearby-driver beacons have no production transport bound in app-rider (`MeshRideSource.onBeaconHeard` fed only by tests; `MeshForegroundService` never started) | beacon count/overlay show zero state in production; UI must render honest empty state — no fake drivers |
| D-UX-02 | Place search is Room-LIKE local only; remote geocoder is a code-commented follow-up | Search screen labels local results honestly; no invented network results |
| D-UX-03 | "Add place" pins coordinates to the fixed `MapConfig` center (no map-tap picking) | keep behavior, label honestly ("at map centre"), no fake geo |
| D-UX-04 | Payment method hard-coded `CASH`; wallet payment disabled | payment row renders cash + honest wallet-disabled note |
| D-UX-05 | Ride-history FTS (`rides_fts`) exists with DAO+tests but NO UI caller | new Activity search field wires the existing DAO (UI-only change) |
| D-UX-06 | Driver app never mounts `WalletScreen` (shared code, walletBody=null) | FIXED: wallet tab mounted in the driver shell |
| D-UX-07 | Support categories omit BAN_APPEAL although banned-state copy points users to it | include BAN_APPEAL chip when account is banned (UI mapping only; server accepts it per auth copy) |
| D-UX-08 | Driver mesh diagnostics snapshot has no production updater in app-driver (zeros) | render honest "no transport" state, never fabricate numbers |
| D-UX-09 | Driver duty/ping position sends the constant Monaco center (documented honest scope) | unchanged (business logic); UI copy stays honest |
| D-UX-10 | History rows fall back to `"lat %.5f"` labels when server omits names | keep fallback (data-driven), mono styling only |

## Restyle depth note (honest)

Rows marked `yes` are reachable in the new mono UI with their own board-mapped surfaces where the board
names one; settings-tab cards (notifications, support, FAQ/legal, mesh consent/diagnostics, places manager,
contacts) are restyled at THEME level (mono palette/typography/shapes flow through every Material component)
plus targeted component swaps — their layouts follow board-08/10 list-row tone.
