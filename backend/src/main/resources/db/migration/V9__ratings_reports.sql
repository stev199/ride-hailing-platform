-- V9 (P8-2): ride ratings (both directions + tips) + ride reports (support queue).
--
-- ride_ratings: ONE rating per rater per ride (unique index, the service also
-- pre-checks -> 409 already_rated; the DB constraint is the hard backstop).
-- stars 1..5 and the RIDER|DRIVER direction are DB-checked; comment (<= 200
-- chars) and tip_minor (>= 0, commission-free rider->driver ledger transfer,
-- posted at rating time with refType 'ride.tip') are service-enforced bounds.
--
-- ride_reports: LOST_ITEM|ISSUE|OTHER reports on rides (spec A-16 lost-and-found
-- + issue workflow), the OPEN|RESOLVED admin support queue. resolution and
-- resolved_by/at are set by exactly one guarded resolve (the PG UPDATE carries
-- the status='OPEN' guard, single-winner like the verification review).
-- All length bounds are CHARACTER bounds in PG (code points, round-37 note) and
-- are enforced server-side with lengthInCodePoints (documented = enforced, D49).

CREATE TABLE ride_ratings (
    id         UUID PRIMARY KEY,
    ride_id    UUID NOT NULL REFERENCES rides(id),
    rater_id   UUID NOT NULL REFERENCES app_user(id),
    rater_role TEXT NOT NULL CHECK (rater_role IN ('RIDER', 'DRIVER')),
    ratee_id   UUID NOT NULL REFERENCES app_user(id),
    stars      INT NOT NULL CHECK (stars BETWEEN 1 AND 5),
    comment    VARCHAR(200),
    tip_minor  BIGINT NOT NULL DEFAULT 0 CHECK (tip_minor >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX uq_ride_ratings_ride_rater ON ride_ratings (ride_id, rater_id);
CREATE INDEX idx_ride_ratings_ratee ON ride_ratings (ratee_id);

CREATE TABLE ride_reports (
    id          UUID PRIMARY KEY,
    ride_id     UUID NOT NULL REFERENCES rides(id),
    reporter_id UUID NOT NULL REFERENCES app_user(id),
    category    TEXT NOT NULL CHECK (category IN ('LOST_ITEM', 'ISSUE', 'OTHER')),
    description VARCHAR(500) NOT NULL,
    status      TEXT NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'RESOLVED')),
    resolution  VARCHAR(500),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_by UUID REFERENCES app_user(id),
    resolved_at TIMESTAMPTZ
);

CREATE INDEX idx_ride_reports_status ON ride_reports (status, created_at DESC);
CREATE INDEX idx_ride_reports_ride ON ride_reports (ride_id);
