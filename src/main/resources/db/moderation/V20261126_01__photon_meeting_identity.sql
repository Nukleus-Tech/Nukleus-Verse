-- Manual staging migration after account-deletion sessions and participant moderation.
BEGIN;
SET LOCAL lock_timeout = '5s';
CREATE TABLE photon_meeting_connections (
    meeting_id varchar(255) NOT NULL,
    user_id bigint NOT NULL,
    channel text NOT NULL CHECK (channel IN ('fusion','voice')),
    session_hash char(64) NOT NULL REFERENCES account_deletion_sessions(token_hash) ON DELETE CASCADE,
    photon_id uuid NOT NULL UNIQUE,
    ticket_hash char(64) NOT NULL UNIQUE,
    redeem_by timestamptz NOT NULL,
    cookie_hash char(64),
    admitted boolean NOT NULL DEFAULT false,
    voice_actor integer CHECK (voice_actor > 0),
    PRIMARY KEY (meeting_id,user_id,channel),
    FOREIGN KEY (meeting_id,user_id) REFERENCES moderation_meeting_members(meeting_id,user_id) ON DELETE CASCADE
);
CREATE INDEX photon_connections_session ON photon_meeting_connections(session_hash);
-- A backend leave/room change must invalidate the old connection even if no Photon leave hook arrives.
CREATE FUNCTION photon_forget_left_meeting() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM photon_meeting_connections WHERE meeting_id=OLD.current_meeting_id AND user_id=OLD.id;
    RETURN NEW;
END $$;
CREATE TRIGGER photon_forget_left_meeting AFTER UPDATE OF current_meeting_id ON users
    FOR EACH ROW WHEN (OLD.current_meeting_id IS DISTINCT FROM NEW.current_meeting_id)
    EXECUTE FUNCTION photon_forget_left_meeting();

CREATE VIEW photon_eligible_sessions AS
SELECT p.meeting_id, p.user_id, s.token_hash FROM moderation_meeting_members p
JOIN meetings m ON m.meeting_id=p.meeting_id AND m.status='ACTIVE'
JOIN users u ON u.id=p.user_id AND u.current_meeting_id=p.meeting_id
JOIN account_deletion_sessions s ON s.user_id=u.id
WHERE upper(coalesce(u.account_status,'')) <> 'BLOCKED'
AND s.scope='FULL' AND s.revoked_at IS NULL AND s.expires_at > statement_timestamp()
AND NOT EXISTS (SELECT 1 FROM account_deletion_requests r WHERE r.user_id=u.id
                AND (r.id>s.request_epoch OR r.status IN ('PENDING','PROCESSING','FAILED')));
COMMIT;
