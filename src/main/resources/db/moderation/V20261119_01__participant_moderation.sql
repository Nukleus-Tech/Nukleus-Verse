-- Manual review and application. No historical membership is inferred.
BEGIN;
CREATE TABLE moderation_meeting_members (
    meeting_id varchar(255) NOT NULL REFERENCES meetings(meeting_id) ON DELETE CASCADE,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    PRIMARY KEY (meeting_id, user_id)
);
CREATE INDEX moderation_members_by_user ON moderation_meeting_members(user_id);

CREATE TABLE user_blocks (
    blocker_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    blocked_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    PRIMARY KEY (blocker_id, blocked_id),
    CHECK (blocker_id <> blocked_id)
);
CREATE INDEX user_blocks_by_target ON user_blocks(blocked_id, blocker_id);

CREATE TABLE user_reports (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    meeting_id varchar(255) NOT NULL,
    reporter_id bigint NOT NULL,
    target_id bigint NOT NULL,
    reason varchar(100) NOT NULL CHECK (length(trim(reason)) > 0),
    comment varchar(1000),
    status varchar(16) NOT NULL DEFAULT 'RECEIVED'
        CHECK (status IN ('RECEIVED','RESOLVED','DISMISSED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    reviewed_by text,
    reviewed_at timestamptz,
    CHECK (reporter_id <> target_id),
    CHECK ((status = 'RECEIVED' AND reviewed_at IS NULL AND reviewed_by IS NULL)
        OR (status <> 'RECEIVED' AND reviewed_at IS NOT NULL AND reviewed_by IS NOT NULL)),
    FOREIGN KEY (meeting_id, reporter_id) REFERENCES moderation_meeting_members ON DELETE CASCADE,
    FOREIGN KEY (meeting_id, target_id) REFERENCES moderation_meeting_members ON DELETE CASCADE
);
CREATE INDEX user_reports_by_reporter ON user_reports(meeting_id, reporter_id);
CREATE INDEX user_reports_by_target ON user_reports(meeting_id, target_id);
COMMIT;
