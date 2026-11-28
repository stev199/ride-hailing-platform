-- V14 (P8-5c): trip share tokens. A participant mints ONE opaque share token per
-- ride; the PUBLIC GET /v1/share/{token} answers a PII-free trip snapshot (status,
-- city, stop names, timestamps - no ids, no coords, no money). Unique partial
-- index: a token maps to at most one ride; NULL rows never collide.

ALTER TABLE rides ADD COLUMN share_token TEXT;
CREATE UNIQUE INDEX idx_rides_share_token ON rides (share_token) WHERE share_token IS NOT NULL;
