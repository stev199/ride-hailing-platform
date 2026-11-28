-- V16 (P8-6): safety incidents - SOS + check-in alerts (R-12) feeding the admin
-- incident workflow. contacts_json = the reporter's emergency-contact snapshot at
-- SOS time (max 5, JSON array of {name, phone}) - later contact edits never rewrite
-- history. Status machine: OPEN -> ACK -> RESOLVED (OPEN may jump to RESOLVED);
-- ack/resolve are guarded single-winner UPDATEs in PgSafetyStore.

CREATE TABLE safety_incidents (
    id UUID PRIMARY KEY,
    ride_id UUID NOT NULL REFERENCES rides(id),
    reporter_id UUID NOT NULL,
    reporter_role TEXT NOT NULL CHECK (reporter_role IN ('RIDER','DRIVER','ADMIN_SUPER','ADMIN_OPS','ADMIN_SUPPORT','ADMIN_FINANCE','ADMIN_VERIFIER','ADMIN_READONLY')),
    type TEXT NOT NULL CHECK (type IN ('SOS','CHECKIN_ALERT')),
    status TEXT NOT NULL CHECK (status IN ('OPEN','ACK','RESOLVED')),
    contacts_json TEXT,
    note TEXT,
    acked_by UUID,
    acked_at TIMESTAMPTZ,
    resolution TEXT,
    resolved_by UUID,
    resolved_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_safety_incidents_created ON safety_incidents (created_at DESC, id);
CREATE INDEX idx_safety_incidents_ride ON safety_incidents (ride_id);
