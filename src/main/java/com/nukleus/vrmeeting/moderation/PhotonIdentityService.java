package com.nukleus.vrmeeting.moderation;

import com.nukleus.vrmeeting.accountdeletion.phase3.JdbcSessionAuthority;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name="nukleus.photon.enabled", havingValue="true")
final class PhotonIdentityService {
    private final JdbcTemplate jdbc;
    private final ModerationService moderation;
    private final PhotonSettings settings;
    private final SecureRandom random = new SecureRandom();
    private static final String ELIGIBLE = """
        exists(select 1 from photon_eligible_sessions e where e.meeting_id=c.meeting_id
               and e.user_id=c.user_id and e.token_hash=c.session_hash)
        """;

    PhotonIdentityService(JdbcTemplate jdbc, ModerationService moderation, PhotonSettings settings) {
        this.jdbc=jdbc; this.moderation=moderation; this.settings=settings;
    }

    record Ticket(String channel,String roomName,String region,String appVersion,String ticket,Instant expiresAt) {
        @Override public String toString() { return "Photon ticket [redacted]"; }
    }
    record Binding(String channel, UUID photonUserId, long userId, Integer voiceActorNumber) {}
    record Admission(UUID id,String proof) {
        @Override public String toString() { return "Photon admission [redacted]"; }
    }

    private String randomSecret() {
        byte[] bytes=new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static boolean channel(String channel) { return "fusion".equals(channel) || "voice".equals(channel); }

    private static String sessionHash(String bearer) {
        if (bearer==null || !bearer.matches("Bearer nv1_[A-Za-z0-9_-]{43}"))
            throw ModerationService.error(HttpStatus.UNAUTHORIZED,"USER_AUTHENTICATION_REQUIRED");
        return JdbcSessionAuthority.digest(bearer.substring(7));
    }

    Ticket ticket(UUID meeting,String channel,String bearer) {
        long user=moderation.caller();
        long requiredUser = settings.requiredProbeUser(channel);
        if (requiredUser != 0 && user != requiredUser && user != settings.alternateProbeUser(channel))
            throw ModerationService.error(HttpStatus.FORBIDDEN,"PHOTON_TEST_ACCOUNT_REQUIRED");
        if (!channel(channel)) throw ModerationService.error(HttpStatus.BAD_REQUEST,"INVALID_CHANNEL");
        String secret=randomSecret();
        var times=jdbc.query("""
            insert into photon_meeting_connections(meeting_id,user_id,channel,session_hash,photon_id,ticket_hash,redeem_by)
            select e.meeting_id,e.user_id,?,e.token_hash,?,?,statement_timestamp()+interval '60 seconds'
            from photon_eligible_sessions e join users u on u.id=e.user_id and u.current_meeting_id=e.meeting_id
            where e.meeting_id=? and e.user_id=? and e.token_hash=? for share of u
            on conflict(meeting_id,user_id,channel) do update set session_hash=excluded.session_hash,
            photon_id=excluded.photon_id,ticket_hash=excluded.ticket_hash,redeem_by=excluded.redeem_by,
            cookie_hash=null,admitted=false,voice_actor=null returning redeem_by
            """,(rs,i)->rs.getTimestamp(1).toInstant(),channel,UUID.randomUUID(),JdbcSessionAuthority.digest(secret),
            meeting.toString(),user,sessionHash(bearer));
        if (times.isEmpty()) throw ModerationService.error(HttpStatus.FORBIDDEN,"ACTIVE_MEMBERSHIP_REQUIRED");
        return new Ticket(channel,PhotonSettings.room(meeting.toString(),channel),settings.region,settings.version,secret,times.get(0));
    }

    Optional<Admission> redeem(String channel,String ticket) {
        if (!channel(channel) || ticket==null || !ticket.matches("[A-Za-z0-9_-]{43}")) return Optional.empty();
        long requiredUser = settings.requiredProbeUser(channel);
        String proof=randomSecret();
        return jdbc.query("""
            update photon_meeting_connections c set cookie_hash=? where channel=? and ticket_hash=? and (?=0 or c.user_id in (?,?))
            and cookie_hash is null and redeem_by>clock_timestamp() and
            """+ELIGIBLE+" returning photon_id",(rs,i)->new Admission(rs.getObject(1,UUID.class),proof),
            JdbcSessionAuthority.digest(proof),channel,JdbcSessionAuthority.digest(ticket),
            requiredUser,requiredUser,settings.alternateProbeUser(channel)).stream().findFirst();
    }

    // Consume a diagnostic credential once without ever admitting it or publishing a binding.
    boolean consumeProbe(String channel, UUID id, String proof, String room) {
        if (settings.probeUser <= 0 || !validProof(proof)) return false;
        return jdbc.update("""
            delete from photon_meeting_connections c where channel=? and photon_id=? and user_id=?
            and cookie_hash=? and not admitted and redeem_by>clock_timestamp()
            and ('nv-' || channel || '-' || meeting_id)=? and
            """+ELIGIBLE, channel, id, settings.probeUser, JdbcSessionAuthority.digest(proof), room)==1;
    }

    boolean admit(String channel,UUID id,String proof,String room,Integer actor) {
        if (!validProof(proof)) return false;
        long requiredUser = settings.requiredProbeUser(channel);
        return jdbc.update("""
            update photon_meeting_connections c set admitted=true,voice_actor=?
            where channel=? and photon_id=? and cookie_hash=? and not admitted and redeem_by>clock_timestamp()
            and ('nv-' || channel || '-' || meeting_id)=? and (?=0 or c.user_id in (?,?)) and
            """+ELIGIBLE,actor,channel,id,JdbcSessionAuthority.digest(proof),room,requiredUser,requiredUser,settings.alternateProbeUser(channel))==1;
    }

    boolean bindVoiceActor(UUID id,String room,int actor) {
        return actor>0 && jdbc.update("""
            update photon_meeting_connections c set voice_actor=? where photon_id=? and channel='voice' and admitted
            and (voice_actor is null or voice_actor=?) and ('nv-voice-' || meeting_id)=? and (?=0 or c.user_id in (?,?)) and
            """+ELIGIBLE,actor,id,actor,room,settings.probeUser,settings.probeUser,settings.alternateProbeUser("voice"))==1;
    }

    void leave(String channel,UUID id,String room) {
        jdbc.update("""
            delete from photon_meeting_connections where channel=? and photon_id=?
            and ('nv-' || channel || '-' || meeting_id)=?
            """,channel,id,room);
    }

    private static boolean validProof(String proof) { return proof!=null && proof.matches("[A-Za-z0-9_-]{43}"); }

    List<Binding> roster(UUID meeting,String bearer) {
        long caller=moderation.caller();
        // Same database snapshot for caller eligibility and peer identities. A sentinel distinguishes
        // an unauthorized caller from a verified member in an empty room.
        var results=jdbc.query("""
            select c.channel,c.photon_id,c.user_id,c.voice_actor from photon_eligible_sessions me
            left join photon_meeting_connections c on c.meeting_id=me.meeting_id and c.admitted
            and (c.channel='fusion' or (c.voice_actor is not null and (?=0 or c.user_id in (?,?)))) and
            """ + ELIGIBLE + " where me.meeting_id=? and me.user_id=? and me.token_hash=? order by c.user_id,c.channel",
            (rs,i)->new Binding(rs.getString(1),rs.getObject(2,UUID.class),rs.getLong(3),rs.getObject(4,Integer.class)),
            settings.probeUser,settings.probeUser,settings.alternateProbeUser("voice"),meeting.toString(),caller,sessionHash(bearer));
        if (results.isEmpty()) throw ModerationService.error(HttpStatus.FORBIDDEN,"ACTIVE_MEMBERSHIP_REQUIRED");
        return results.stream().filter(b->b.photonUserId()!=null).toList();
    }

    void logout(String bearer) {
        jdbc.update("update account_deletion_sessions set revoked_at=now() where token_hash=? and user_id=? and revoked_at is null",
                sessionHash(bearer),moderation.caller());
    }
}

