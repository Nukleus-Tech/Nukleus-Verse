package com.nukleus.vrmeeting.repository;

import com.nukleus.vrmeeting.model.Meeting;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface MeetingRepository extends JpaRepository<Meeting, Long> {

    // PostgreSQL releases these transaction-scoped locks on commit or rollback.
    @Query(value = "select 1 from pg_advisory_xact_lock(hashtext(?1), hashtext(?2))", nativeQuery = true)
    int lockCreateKey(String namespace, String key);

    Meeting findByRoomCodeAndStatus(String roomCode, String status);

    Meeting findByMeetingId(String meetingId);

    List<Meeting> findTop5ByOrderByCreatedAtDesc();

    List<Meeting> findByHostEmailIgnoreCase(String hostEmail);

    Optional<Meeting> findFirstByHostEmailIgnoreCaseAndStatusOrderByCreatedAtDesc(
            String hostEmail,
            String status
    );

    @Query(value = """
            SELECT COUNT(*)
            FROM meetings
            WHERE DATE(created_at AT TIME ZONE 'Asia/Kolkata') = CURRENT_DATE
            """, nativeQuery = true)
    long countTodayMeetings();
}
