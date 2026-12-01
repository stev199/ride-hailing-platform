-- V21: P9-4 security center (spec admin §security center; hard constraint 8
-- GDPR-style requests). ONE workflow queue + the login-sighting memory.
--
-- security_event: NEW_DEVICE / NEW_IP / FAILED_LOGIN_SPIKE (detection, appended
-- by the auth routes) + DOC_RECHECK / DATA_EXPORT_REQUEST / DATA_DELETE_REQUEST
-- (workflow). user_id is NULLABLE: spike events key on the ATTEMPTED identifier,
-- which may match no account. detail carries the device label / IP / spike key /
-- note - admin-only SECURITY_READ surface (PII minimization: never in the event
-- chain).
--
-- security_sighting: the (user, kind, key) memory that makes NEW_DEVICE/NEW_IP
-- fire EXACTLY once per unseen device label / client IP.
CREATE TABLE security_event (
    id                     UUID PRIMARY KEY,
    type                   VARCHAR(32) NOT NULL CHECK (type IN ('NEW_DEVICE', 'NEW_IP', 'FAILED_LOGIN_SPIKE', 'DOC_RECHECK', 'DATA_EXPORT_REQUEST', 'DATA_DELETE_REQUEST')),
    user_id                UUID REFERENCES app_user(id),
    detail                 VARCHAR(256),
    status                 VARCHAR(16) NOT NULL CHECK (status IN ('OPEN', 'RESOLVED')),
    created_at_epoch_sec   BIGINT NOT NULL,
    resolved_at_epoch_sec  BIGINT,
    resolution             VARCHAR(512)
);

CREATE INDEX idx_security_event_status_created ON security_event (status, created_at_epoch_sec DESC);
CREATE INDEX idx_security_event_type ON security_event (type, created_at_epoch_sec DESC);
CREATE INDEX idx_security_event_user ON security_event (user_id, created_at_epoch_sec DESC);

CREATE TABLE security_sighting (
    user_id                UUID NOT NULL REFERENCES app_user(id),
    kind                   VARCHAR(16) NOT NULL,
    key                    VARCHAR(256) NOT NULL,
    first_seen_epoch_sec   BIGINT NOT NULL,
    PRIMARY KEY (user_id, kind, key)
);
