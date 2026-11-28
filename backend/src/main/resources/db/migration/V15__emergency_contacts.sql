-- V15 (P8-6): per-user emergency contacts (rider OR driver, max 5 service-enforced).
-- No FK on user_id (same shape as ride_reports.reporter_id - the users store owns
-- identity; contact rows follow the owner's lifecycle via the delete route).

CREATE TABLE emergency_contacts (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    name TEXT NOT NULL,
    phone TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_emergency_contacts_user ON emergency_contacts (user_id, created_at);
