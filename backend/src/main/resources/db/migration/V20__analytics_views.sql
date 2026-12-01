-- V20 (P9-3): analytics views (spec admin §analytics: rides-per-day/week, revenue
-- by fee type, completion + cancel rates, active users, driver utilization - SQL
-- views behind RBAC ANALYTICS_READ; no paid services, self-hosted only).
--
-- The views do the HEAVY grouping (per-day) once; the store (PgAnalyticsStore)
-- adds the caller's window predicate (day >= cutoff) and re-groups in SQL. Every
-- view is a plain SELECT over the existing tables - no backfill, no destructive
-- pass (D33 forward-fix style), and NOTHING here is user-writable (admin-read
-- only, RBAC enforced at the routes).

CREATE VIEW v_analytics_rides_daily_status AS
SELECT date_trunc('day', created_at)  AS day,
       status,
       COUNT(*)                       AS rides
FROM rides
GROUP BY 1, 2;

CREATE VIEW v_analytics_platform_revenue_daily AS
-- Platform revenue = CREDIT legs INTO the platform fee wallet (owner_id =
-- 'platform', RideService.PLATFORM_ACCOUNT) grouped by the transaction's
-- ref_type (ride.completed commission, ride.cancelled fees, ride.refunded,
-- admin_credit, ...). Tips are commission-free rider->driver legs - the
-- platform wallet never sees them, so they are honestly absent here.
SELECT date_trunc('day', t.created_at) AS day,
       t.ref_type                      AS ref_type,
       SUM(e.amount)                   AS credited_minor,
       COUNT(*)                        AS transactions
FROM ledger_entry e
JOIN ledger_transaction t ON t.id = e.transaction_id
JOIN wallet w             ON w.id = e.wallet_id
WHERE e.direction = 'CREDIT' AND w.owner_id = 'platform'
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
