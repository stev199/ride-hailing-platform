-- V22 (S-09): system (non-user) wallets for platform money postings.
--
-- PROBLEM (BACKLOG S-09, discovered by the run 46577688536 V20 verdict, r51):
-- wallet.owner_id is `UUID NOT NULL REFERENCES app_user(id)` (V1), but the
-- double-entry money flow posts to SYSTEM owners that are not users:
--   - RideService.PLATFORM_ACCOUNT      = "platform"              (cancel-fee income)
--   - WalletService.PLATFORM_FEE_OWNER  = "platform:points-fees"  (points commission)
-- The in-memory store keys wallets by arbitrary owner strings and accepts both;
-- the PG store bound the owner through ?::uuid, so ANY fee posting on PG threw at
-- ensureWallet ('platform' is not a uuid). CI PG paths never posted fees, so the
-- gap stayed latent - the r51 V20 correction worked around it by keying the
-- revenue view on ref_type instead of the wallet owner.
--
-- FIX SHAPE (forward-fix, D33; additive only - no existing row is touched):
-- owner_id becomes NULLABLE and a parallel TEXT `owner` column carries system
-- owners. A CHECK pins the invariant EXACTLY ONE of the two is set, so a wallet
-- is either a user wallet (owner_id, unchanged FK) or a system wallet (owner
-- text). A partial UNIQUE index keeps (owner, currency) unique for system
-- wallets - the same uniqueness the (owner_id, currency) UNIQUE gives user
-- wallets, and the conflict target ensureWallet upserts on.
--
-- The revenue view (V20) stays untouched: its ref_type predicate remains the
-- storage-native equivalent of the in-memory owner filter for today's posting
-- topology, and V20 is already applied in CI (checksum-locked, r51 lesson).

ALTER TABLE wallet ALTER COLUMN owner_id DROP NOT NULL;
ALTER TABLE wallet ADD COLUMN owner TEXT;
ALTER TABLE wallet ADD CONSTRAINT wallet_owner_exclusive CHECK (
    (owner_id IS NULL) <> (owner IS NULL)
);
CREATE UNIQUE INDEX wallet_owner_text_currency_idx ON wallet (owner, currency) WHERE owner IS NOT NULL;
