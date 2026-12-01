-- V23 (Part C Stage 5): the backend mesh-gateway surfaces.
-- mesh_origin_keys: the mesh identity registry - a rider/driver registers their
-- Ed25519 origin-signing key + X25519 seal-target key while ONLINE (POST
-- /v1/mesh/keys); the mesh path verifies origin signatures against it later.
-- Rotation: a newer epoch for the same owner revokes older rows (partial unique
-- index on the ACTIVE row per owner+epoch); admin revoke flips revoked=true
-- (MESH_ADMIN, audited).
-- mesh_gateway_calls: the admin-only mesh tables (spec Stage 5: origin channel,
-- gateway id, hop count, path, retries/failovers). UNIQUE(msg_id) is the durable
-- replay guard - the fast in-memory ReplayCache rejects duplicates first.
-- RIDER/DRIVER hold no MESH_READ/MESH_ADMIN perms (Rbac.kt emptySet) - driver
-- blindness holds at the RBAC layer by construction.

CREATE TABLE mesh_origin_keys (
    owner_id TEXT NOT NULL,
    public_key_raw TEXT NOT NULL,
    sealing_key_raw TEXT NOT NULL,
    epoch INT NOT NULL,
    revoked BOOLEAN NOT NULL DEFAULT FALSE,
    registered_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (owner_id, epoch)
);

CREATE UNIQUE INDEX idx_mesh_origin_keys_active ON mesh_origin_keys (owner_id)
    WHERE revoked = FALSE;

CREATE TABLE mesh_gateway_calls (
    id UUID PRIMARY KEY,
    msg_id TEXT NOT NULL UNIQUE,
    origin_channel TEXT NOT NULL,
    gateway_id TEXT NOT NULL,
    hop_count INT NOT NULL,
    path JSONB NOT NULL DEFAULT '[]',
    retries INT NOT NULL DEFAULT 0,
    failovers INT NOT NULL DEFAULT 0,
    ride_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_mesh_gateway_calls_created ON mesh_gateway_calls (created_at DESC, id);
