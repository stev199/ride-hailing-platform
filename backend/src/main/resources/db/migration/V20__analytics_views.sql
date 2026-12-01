-- V20 (P9-3): analytics views (spec admin §analytics: rides-per-day/week, revenue
-- by fee type, completion + cancel rates, active users, driver utilization - SQL
-- views behind RBAC ANALYTICS_READ; no paid services, self-hosted only).
--
-- The views do the HEAVY grouping (per-day) once; the store (PgAnalyticsStore)
-- adds the caller's window predicate (day >= cutoff) and re-groups in SQL. Every
-- view is a plain SELECT over the existing tables - no backfill, no destructive
-- pass (D33 forward-fix style), and NOTHING here is user-writable (admin-read
-- only, RBAC enforced at the routes).
--
-- HONESTY NOTE (2026-12-01, P9-4 session; CI run 46577688536 verdict): the first
-- draft filtered the revenue view on `w.owner_id = 'platform'`, but wallet.owner_id
-- is `UUID NOT NULL REFERENCES app_user(id)` (V1) - PG cast the literal and every
-- PG test died in Flyway. The file never applied successfully in ANY environment,
-- so it is corrected IN PLACE (same rationale as the D33 forward-fix: there is no
-- history to preserve). Platform income = the cancel-fee CREDIT legs
-- (ref_type = 'ride.cancelled'), which is EXACTLY what the in-memory port counts
-- (InMemoryAnalyticsStore matches wallets with ownerId == RideService.PLATFORM_ACCOUNT
-- = "platform"; the commission legs land on the SEPARATE "platform:points-fees"
-- wallet and are excluded on BOTH ports). KNOWN GAP recorded as follow-up: the
-- platform fee wallets themselves cannot exist on PG (owner_id is an app_user FK),
-- so fee POSTINGS on PG throw at ensureWallet - pre-existing latent gap, not
-- introduced by this view; tracked in BACKLOG.

CREATE VIEW v_analytics_rides_daily_status AS
SELECT date_trunc('day', created_at)  AS day,
       status,
       COUNT(*)                       AS rides
FROM rides
GROUP BY 1, 2;

CREATE VIEW v_analytics_platform_revenue_daily AS
-- Platform revenue = the cancel-fee income (ref_type = 'ride.cancelled'): the
-- ONLY ref_type whose CREDIT legs target a platform wallet (RideService.cancel).
-- Free cancels post nothing; tips are commission-free rider->driver legs and
-- honestly absent; refunds/admin credits/wallet transfers credit USER wallets.
-- PG cannot host a 'platform' owner row (wallet.owner_id is an app_user FK) -
-- the ref_type predicate is the storage-native equivalent of the in-memory
-- owner filter, and the latent ensureWallet gap on PG is recorded in BACKLOG.
SELECT date_trunc('day', t.created_at) AS day,
       t.ref_type                      AS ref_type,
       SUM(e.amount)                   AS credited_minor,
       COUNT(*)                        AS transactions
FROM ledger_entry e
JOIN ledger_transaction t ON t.id = e.transaction_id
WHERE e.direction = 'CREDIT' AND t.ref_type = 'ride.cancelled'
GROUP BY 1, 2;

CREATE VIEW v_analytics_driver_rides_daily AS
-- Driver utilization shape: rides with an ASSIGNED driver, per day per driver.
-- REQUESTED rows never appear (driver_id is null until the claim).
SELECT date_trunc('day', created_at) AS day,
       driver_id,
       COUNT(*)                      AS rides
FROM rides
WHERE driver_id IS NOT NULL
GROUP BY 1, 2;
