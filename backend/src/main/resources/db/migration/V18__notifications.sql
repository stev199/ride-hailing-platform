-- V18 (P9-1): notifications + per-user notification preferences (spec delivery
-- plan 9: notifications, messaging, bans, analytics, security center, history
-- viewer). Notifications are DERIVED from the event chain by the
-- NotificationEventTap (support answers, ticket resolves, ride transitions,
-- safety incident ack/resolve); the rows are the USER-FACING projection.
-- read_at is NULL while unread; prefs ride in a 1:1 table (NULL = defaults).

CREATE TABLE notifications (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    category TEXT NOT NULL CHECK (category IN ('RIDES','CHAT','SUPPORT','SAFETY')),
    title TEXT NOT NULL,
    body TEXT NOT NULL,
    ride_id UUID,
    ticket_id UUID,
    read_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_notifications_user ON notifications (user_id, created_at DESC, id);
CREATE INDEX idx_notifications_unread ON notifications (user_id, read_at) WHERE read_at IS NULL;

CREATE TABLE notification_prefs (
    user_id UUID PRIMARY KEY,
    categories TEXT NOT NULL,
    quiet_start_hour INT NOT NULL CHECK (quiet_start_hour BETWEEN 0 AND 23),
    quiet_end_hour INT NOT NULL CHECK (quiet_end_hour BETWEEN 0 AND 23),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
