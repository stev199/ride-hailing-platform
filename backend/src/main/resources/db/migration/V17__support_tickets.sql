-- V17 (P8-7): support tickets + threaded messages (spec: rider/driver support
-- tickets w/ chat thread; admin support inbox w/ SLA timers). ride_id is NULLABLE -
-- not every ticket is about a specific ride (billing/account issues). The SLA timer
-- is COMPUTED, not stored: first_response_at (first admin message) anchors the
-- 24h first-response clock; the inbox UI derives breached = OPEN && past due.

CREATE TABLE support_tickets (
    id UUID PRIMARY KEY,
    ride_id UUID REFERENCES rides(id),
    creator_id UUID NOT NULL,
    creator_role TEXT NOT NULL CHECK (creator_role IN ('RIDER','DRIVER','ADMIN_SUPER','ADMIN_OPS','ADMIN_SUPPORT','ADMIN_FINANCE','ADMIN_VERIFIER','ADMIN_READONLY')),
    category TEXT NOT NULL CHECK (category IN ('ISSUE','LOST_ITEM','BILLING','SAFETY','OTHER')),
    subject TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('OPEN','ANSWERED','RESOLVED')),
    resolution TEXT,
    resolved_by UUID,
    resolved_at TIMESTAMPTZ,
    first_response_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_support_tickets_status ON support_tickets (status, created_at DESC, id);
CREATE INDEX idx_support_tickets_creator ON support_tickets (creator_id, created_at DESC);

CREATE TABLE support_messages (
    id UUID PRIMARY KEY,
    ticket_id UUID NOT NULL REFERENCES support_tickets(id) ON DELETE CASCADE,
    sender_id UUID NOT NULL,
    sender_role TEXT NOT NULL CHECK (sender_role IN ('RIDER','DRIVER','ADMIN_SUPER','ADMIN_OPS','ADMIN_SUPPORT','ADMIN_FINANCE','ADMIN_VERIFIER','ADMIN_READONLY')),
    body TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_support_messages_ticket ON support_messages (ticket_id, created_at, id);
