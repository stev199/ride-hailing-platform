-- V19 (P9-2): bans + moderation - ban reason + duration columns on app_user, and
-- the BAN_APPEAL support-ticket category (the appeal path rides the P8-7 ticket
-- surface: a banned user creates a BAN_APPEAL ticket; admins answer it in the same
-- inbox). BANNED_TEMP with a passed banned_until auto-lifts on access (login/token
-- check) - there is no separate unban ticker; the read path is the ticker (honest,
-- and the audit trail keeps the flip visible via the next admin.user.updated? no:
-- the auto-lift is NOT an admin action - it writes the store directly without an
-- audit event, which is correct: nobody acted).

ALTER TABLE app_user
    ADD COLUMN banned_reason TEXT,
    ADD COLUMN banned_until TIMESTAMPTZ;

ALTER TABLE support_tickets DROP CONSTRAINT support_tickets_category_check;
ALTER TABLE support_tickets ADD CONSTRAINT support_tickets_category_check
    CHECK (category IN ('ISSUE','LOST_ITEM','BILLING','SAFETY','OTHER','BAN_APPEAL'));
