-- Round-39 (P8-4): rides table was missing quote_metered_cap_minor - PgRideStore
-- has read/written that column since P4-2 (b3fcabc), but no migration ever
-- created it and no test inserted a ride row through PG until RideStoreContractTest
-- exercised the rides table end-to-end (PSQLException: column does not exist).
-- Semantics match the Kotlin model: 0 = no metered cap (same DEFAULT pattern as
-- cancel_fee_minor / discount_minor).
ALTER TABLE rides ADD COLUMN IF NOT EXISTS quote_metered_cap_minor BIGINT NOT NULL DEFAULT 0;
