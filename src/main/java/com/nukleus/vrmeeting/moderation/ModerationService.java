package com.nukleus.vrmeeting.moderation;

import com.nukleus.vrmeeting.accountdeletion.AccountDeletionException;
import com.nukleus.vrmeeting.accountdeletion.phase3.AuthenticatedRouteGuard;
import java.time.Instant;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name = "nukleus.moderation.enabled", havingValue = "true")
public class ModerationService {
    private final JdbcTemplate jdbc;
    private final AuthenticatedRouteGuard guard;

    public ModerationService(JdbcTemplate jdbc, AuthenticatedRouteGuard guard) {
        this.jdbc = jdbc;
        this.guard = guard;
    }

    long caller() {
        if (!guard.enabled()) throw error(HttpStatus.SERVICE_UNAVAILABLE, "VERIFIED_SESSIONS_REQUIRED");
        return guard.currentUserId();
    }

    public void recordVerifiedJoin(String meeting, long user) {
        if (!guard.enabled()) return;
        if (caller() != user) throw error(HttpStatus.FORBIDDEN, "ACCOUNT_OWNERSHIP_REQUIRED");
        jdbc.update("""
            insert into moderation_meeting_members(meeting_id, user_id) values (?, ?)
            on conflict (meeting_id, user_id) do nothing
            """, meeting, user);
    }

    record Receipt(long reportId, String status) {}
    record Report(long reportId, String meetingId, long reporterId, String reporterEmail,
                  long targetUserId, String targetUserEmail, String reason,
                  String comment, String status, Instant createdAt, String reviewedBy, Instant reviewedAt) {}

    Receipt report(String meeting, long target, String reason, String comment) {
        long reporter = caller();
        requireOther(reporter, target);
        var ids = jdbc.queryForList("""
            insert into user_reports(meeting_id, reporter_id, target_id, reason, comment)
            select a.meeting_id, a.user_id, b.user_id, ?, ?
            from moderation_meeting_members a join moderation_meeting_members b using (meeting_id)
            where a.meeting_id = ? and a.user_id = ? and b.user_id = ?
            returning id
            """, Long.class, reason.strip(), comment == null ? null : comment.strip(), meeting, reporter, target);
        if (ids.isEmpty()) throw error(HttpStatus.FORBIDDEN, "VERIFIED_MEMBERSHIP_REQUIRED");
        return new Receipt(ids.get(0), "RECEIVED");
    }

    void setBlocked(long target, boolean blocked) {
        long owner = caller();
        requireOther(owner, target);
        if (!blocked) {
            jdbc.update("delete from user_blocks where blocker_id=? and blocked_id=?", owner, target);
            return;
        }
        // Insertion and target lookup share the same snapshot; distinguish an absent target from a retry.
        Boolean found = jdbc.queryForObject("""
            with target as (select id from users where id=?),
            inserted as (insert into user_blocks(blocker_id,blocked_id) select ?,id from target
                         on conflict (blocker_id,blocked_id) do nothing)
            select exists(select 1 from target)
            """, Boolean.class, target, owner);
        if (!Boolean.TRUE.equals(found)) throw error(HttpStatus.NOT_FOUND, "TARGET_NOT_FOUND");
    }

    List<Long> blockedUsers() {
        return jdbc.queryForList("select blocked_id from user_blocks where blocker_id=? order by blocked_id",
            Long.class, caller());
    }

    // Verified create/join history and the current backend room must agree for caller and peers.
    private static final String LIVE_MEMBERS = """
            with live as (
                select u.id, u.name from moderation_meeting_members p join meetings m using (meeting_id)
                join users u on u.id=p.user_id and u.current_meeting_id=p.meeting_id
                where p.meeting_id=? and m.status='ACTIVE'
                and upper(coalesce(u.account_status,'')) <> 'BLOCKED'
                and not exists (select 1 from account_deletion_requests r where r.user_id=u.id
                    and r.status in ('PENDING','PROCESSING','FAILED'))
            )
            """;

    record Participant(long userId, String displayName) {}

    List<Participant> participants(String meeting) {
        long user = caller();
        var members = jdbc.query(LIVE_MEMBERS + """
            select id, name from live where exists (select 1 from live where id=?) order by id
            """, (row, index) -> {
                String name = row.getString("name");
                return new Participant(row.getLong("id"), name == null || name.isBlank() ? "Participant" : name.strip());
            }, meeting, user);
        // An authorized caller is always present in the snapshot, including in a single-person meeting.
        if (members.isEmpty()) throw error(HttpStatus.FORBIDDEN, "ACTIVE_MEMBERSHIP_REQUIRED");
        return members.stream().filter(member -> member.userId() != user).toList();
    }

    List<Long> voicePermissions(String meeting) {
        long user = caller();
        // Include the caller as a sentinel. Empty then means no verified live membership.
        var allowed = jdbc.queryForList(LIVE_MEMBERS + """
            select peer.id from live me cross join live peer where me.id=?
            and not exists (select 1 from user_blocks b
                where (b.blocker_id=me.id and b.blocked_id=peer.id)
                   or (b.blocker_id=peer.id and b.blocked_id=me.id))
            order by peer.id
            """, Long.class, meeting, user);
        if (!allowed.contains(user)) throw error(HttpStatus.FORBIDDEN, "ACTIVE_MEMBERSHIP_REQUIRED");
        return allowed.stream().filter(peer -> peer != user).toList();
    }

    List<Report> reports(long before, int limit) {
        if (before < 1 || limit < 1 || limit > 100) throw error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        return jdbc.query("""
            select r.id, r.meeting_id, r.reporter_id, reporter.email as reporter_email,
                   r.target_id, target.email as target_user_email, r.reason, r.comment, r.status,
                   r.created_at, r.reviewed_by, r.reviewed_at
            from user_reports r
            left join users reporter on reporter.id = r.reporter_id
            left join users target on target.id = r.target_id
            where r.id < ? order by r.id desc limit ?
            """, (r, i) -> {
                var reviewedAt = r.getTimestamp("reviewed_at");
                return new Report(r.getLong("id"), r.getString("meeting_id"), r.getLong("reporter_id"),
                    r.getString("reporter_email"), r.getLong("target_id"), r.getString("target_user_email"),
                    r.getString("reason"), r.getString("comment"), r.getString("status"),
                    r.getTimestamp("created_at").toInstant(), r.getString("reviewed_by"),
                    reviewedAt == null ? null : reviewedAt.toInstant());
            }, before, limit);
    }

    @Transactional
    public Receipt review(long id, String status, String reviewer) {
        if (!"RESOLVED".equals(status) && !"DISMISSED".equals(status))
            throw error(HttpStatus.BAD_REQUEST, "INVALID_STATUS");
        var current = jdbc.queryForList("select status from user_reports where id=? for update", String.class, id);
        if (current.isEmpty()) throw error(HttpStatus.NOT_FOUND, "REPORT_NOT_FOUND");
        if (current.get(0).equals(status)) return new Receipt(id, status);
        if (!current.get(0).equals("RECEIVED")) throw error(HttpStatus.CONFLICT, "REPORT_ALREADY_REVIEWED");
        jdbc.update("update user_reports set status=?,reviewed_at=now(),reviewed_by=? where id=?", status, reviewer, id);
        return new Receipt(id, status);
    }

    private static void requireOther(long owner, long target) {
        if (target <= 0) throw error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        if (owner == target) throw error(HttpStatus.BAD_REQUEST, "SELF_TARGET");
    }

    static AccountDeletionException error(HttpStatus status, String code) {
        return new AccountDeletionException(status, code);
    }
}
