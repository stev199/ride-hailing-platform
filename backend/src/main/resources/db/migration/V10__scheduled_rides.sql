-- V10 (P8-3): scheduled rides - rider books a future pickup; the dispatch poller
-- converts a SCHEDULED row into a REAL ride (RideService.create) inside the admin
-- configured dispatch lead window, so the signed quote is issued at DISPATCH time
-- (correct pricing at the moment the trip actually enters the dispatch pool).
--
-- status state machine (enforced in code, stored here):
--   SCHEDULED -> DISPATCHED          (poller created the ride; ride_id set)
--   SCHEDULED -> CANCELLED_BY_RIDER  (owner cancel before dispatch; fee-free -
--                                     nothing was ever held for a scheduled ride)
--   SCHEDULED -> CANCELLED_BY_ADMIN  (platform abort before dispatch)
--   SCHEDULED -> DISPATCH_FAILED     (attempts >= maxAttempts; the ride was never
--                                     created - e.g. wallet drained, promo gone)
-- DISPATCHED/CANCELLED_*/DISPATCH_FAILED are terminal (the created ride has its own
-- lifecycle in `rides`).
--
-- reminder hooks v1 = event-chain only (no push channel exists yet, honest scope):
-- the poller appends `scheduled.ride.reminder` ONCE when now >= scheduled_for -
-- dispatchLeadTimeSec (reminder_sent guards the single shot) and
-- `scheduled.ride.dispatched` when the real ride is created.
--
-- attempt counting: every failed dispatch attempt increments `attempts`; at the
-- configured maxAttempts the row goes DISPATCH_FAILED (terminal) - a flapping
-- dependency can never spin forever.

CREATE TABLE scheduled_rides (
    id              UUID PRIMARY KEY,
    rider_id        UUID NOT NULL REFERENCES app_user(id),
    city            TEXT NOT NULL,
    ride_type       TEXT NOT NULL,
    payment_method  TEXT NOT NULL,
    note            TEXT,
    pickup_lat      DOUBLE PRECISION NOT NULL,
    pickup_lon      DOUBLE PRECISION NOT NULL,
    dropoff_lat     DOUBLE PRECISION NOT NULL,
    dropoff_lon     DOUBLE PRECISION NOT NULL,
    pickup_name     TEXT,
    dropoff_name    TEXT,
    scheduled_for   TIMESTAMPTZ NOT NULL,
    status          TEXT NOT NULL DEFAULT 'SCHEDULED' CHECK (status IN
                        ('SCHEDULED', 'DISPATCHED', 'CANCELLED_BY_RIDER',
                         'CANCELLED_BY_ADMIN', 'DISPATCH_FAILED')),
    ride_id         UUID REFERENCES rides(id),
    attempts        INT NOT NULL DEFAULT 0,
    reminder_sent   BOOLEAN NOT NULL DEFAULT false,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Dispatch poll: SCHEDULED rows by pickup time (service slices by the lead window).
CREATE INDEX idx_scheduled_rides_dispatch ON scheduled_rides (status, scheduled_for);
-- Rider history listing, newest first (same shape as idx_rides_rider).
CREATE INDEX idx_scheduled_rides_rider ON scheduled_rides (rider_id, created_at DESC);
