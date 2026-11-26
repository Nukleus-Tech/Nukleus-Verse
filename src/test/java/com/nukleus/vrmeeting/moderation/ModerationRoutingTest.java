package com.nukleus.vrmeeting.moderation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nukleus.vrmeeting.accountdeletion.*;
import com.nukleus.vrmeeting.accountdeletion.phase2.PendingDeletionAccessAdapter;
import com.nukleus.vrmeeting.accountdeletion.phase3.*;
import com.nukleus.vrmeeting.controller.MeetingController;
import com.nukleus.vrmeeting.model.*;
import com.nukleus.vrmeeting.repository.*;
import jakarta.servlet.FilterChain;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModerationRoutingTest {
    final Phase3Properties config = new Phase3Properties();
    final JdbcSessionAuthority sessions = mock(JdbcSessionAuthority.class);
    final PendingDeletionAccessAdapter access = mock(PendingDeletionAccessAdapter.class);
    final OperationFence fence = mock(OperationFence.class);
    final IntegrationRoutes routes = new IntegrationRoutes(config, new AccountDeletionProperties(),
        sessions, access, fence, new ObjectMapper());

    @Test void participantEndpointsAlwaysUseVerifiedNormalSession() throws Exception {
        config.setEnabled(true);
        when(fence.acquire(false)).thenReturn(mock(OperationFence.Lease.class));
        var auth = UsernamePasswordAuthenticationToken.authenticated("synthetic", null, List.of());
        when(sessions.authenticate("Bearer synthetic")).thenReturn(auth);
        for (String path : List.of("/reports","/me/blocked-users","/me/blocked-users/2",
                                   "/api/meeting/abc/voice-permissions")) {
            var req = new MockHttpServletRequest("GET", path);
            req.addHeader("Authorization","Bearer synthetic");
            var res = new MockHttpServletResponse();
            routes.route(req, res, (a,b) -> assertSame(auth, SecurityContextHolder.getContext().getAuthentication()),
                () -> fail("User endpoints must not accept legacy admin authentication"));
            assertEquals(200,res.getStatus());
            assertNull(SecurityContextHolder.getContext().getAuthentication());
        }
        verify(access, times(4)).authorize(auth, PendingDeletionAccessAdapter.Operation.NORMAL);
    }

    @Test void expiredMissingAndAdminBearerAreRejectedOnParticipantRoutes() throws Exception {
        config.setEnabled(true);
        when(fence.acquire(false)).thenReturn(mock(OperationFence.Lease.class));
        // Real token-format check rejects missing and admin JWT-shaped credentials before database access.
        var authority = new JdbcSessionAuthority(null,null,null,config,fence,java.time.Clock.systemUTC());
        var actual = new IntegrationRoutes(config,new AccountDeletionProperties(),authority,access,fence,new ObjectMapper());
        for (String path : List.of("/reports","/me/blocked-users/2")) {
            for (String header : List.of("", "Bearer synthetic.admin.jwt")) {
                var req = new MockHttpServletRequest("POST",path);
                if (!header.isEmpty()) req.addHeader("Authorization",header);
                var res = new MockHttpServletResponse();
                actual.route(req,res,(a,b) -> fail(), () -> fail());
                assertEquals(401,res.getStatus());
            }
        }
        when(sessions.authenticate(any())).thenThrow(new AccountDeletionException(HttpStatus.UNAUTHORIZED,"SESSION_NOT_VERIFIED"));
        var res = new MockHttpServletResponse();
        routes.route(new MockHttpServletRequest("GET","/me/blocked-users"),res,(a,b) -> fail(), () -> fail());
        assertEquals(401,res.getStatus());
    }

    @Test void disabledSessionsFailClosedAndAdminStaysWithExistingFilter() throws Exception {
        var res = new MockHttpServletResponse();
        routes.route(new MockHttpServletRequest("POST","/reports"),res,(a,b) -> fail(), () -> fail());
        assertEquals(503,res.getStatus());
        config.setEnabled(true);
        when(fence.acquire(false)).thenReturn(mock(OperationFence.Lease.class));
        var legacy = mock(IntegrationRoutes.LegacyFilter.class);
        routes.route(new MockHttpServletRequest("GET","/api/admin/reports"),
            new MockHttpServletResponse(),mock(FilterChain.class),legacy);
        verify(legacy).run();
        verifyNoInteractions(sessions);
    }

    @Test void reportQueueRequiresExternalAdminKeyAndRotationRejectsEarlierTokens() {
        var jwt = new com.nukleus.vrmeeting.security.JwtUtil();
        var admin = UsernamePasswordAuthenticationToken.authenticated("admin@example.invalid", null,
            List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")));
        var controller = new AdminReportController(mock(ModerationService.class), jwt);
        var denied = assertThrows(AccountDeletionException.class, () -> controller.queue(admin,50,10));
        assertEquals("ADMIN_SIGNING_KEY_REQUIRED",denied.getCode());
        var old = jwt.generateToken(admin.getName());
        assertTrue(jwt.validateToken(old));
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        ReflectionTestUtils.invokeMethod(jwt,"configureAdminKey",Base64.getEncoder().encodeToString(key));
        assertFalse(jwt.validateToken(old));
        assertTrue(jwt.validateToken(jwt.generateToken(admin.getName())));
        assertDoesNotThrow(() -> controller.queue(admin,50,10));
    }

    @Test void successfulMeetingCreateAndJoinRecordResolvedIdsOnly() {
        var meetings = mock(MeetingRepository.class);
        var users = mock(UserRepository.class);
        var moderation = mock(ModerationService.class);
        var controller = new MeetingController();
        ReflectionTestUtils.setField(controller,"meetingRepository",meetings);
        ReflectionTestUtils.setField(controller,"userRepository",users);
        ReflectionTestUtils.setField(controller,"deletionGuard",mock(AuthenticatedRouteGuard.class));
        ReflectionTestUtils.setField(controller,"moderation",moderation);
        var host = mock(User.class); var guest = mock(User.class);
        when(host.getId()).thenReturn(11L); when(guest.getId()).thenReturn(22L);
        when(users.findByEmailIgnoreCase("a@example.invalid")).thenReturn(host);
        when(users.findByEmailIgnoreCase("b@example.invalid")).thenReturn(guest);
        when(meetings.save(any(Meeting.class))).thenAnswer(i -> i.getArgument(0));
        var req = new Meeting();
        req.setHostEmail("a@example.invalid"); req.setRoomCode("1234");
        var created = controller.createMeeting(req);
        assertEquals(true,created.get("success"));
        String id = (String) created.get("meetingId");
        verify(moderation).recordVerifiedJoin(id,11L);
        assertEquals(false,controller.joinMeeting(Map.of("roomCode","9999","userEmail","b@example.invalid")).get("success"));
        req.setMeetingId(id);
        when(meetings.findByRoomCodeAndStatus("1234","ACTIVE")).thenReturn(req);
        assertEquals(true,controller.joinMeeting(Map.of("roomCode","1234","userEmail","b@example.invalid")).get("success"));
        verify(moderation).recordVerifiedJoin(id,22L);
        verifyNoMoreInteractions(moderation);
    }
}
