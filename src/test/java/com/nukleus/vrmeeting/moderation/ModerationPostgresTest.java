package com.nukleus.vrmeeting.moderation;

import com.nukleus.vrmeeting.accountdeletion.*;
import com.nukleus.vrmeeting.accountdeletion.phase2.*;
import com.nukleus.vrmeeting.accountdeletion.phase3.*;
import com.nukleus.vrmeeting.model.User;
import com.nukleus.vrmeeting.repository.UserRepository;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

// Starts a private, disposable PostgreSQL cluster. Never accepts a database URL or project configuration.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="MODERATION_TEST_PG_BIN", matches=".+")
class ModerationPostgresTest {
    @TempDir static Path temp;
    static final String ROOM = "e1d19e30-f195-47dc-9009-1c184bc5f71d";
    static final String VOICE = "/api/meeting/" + ROOM + "/voice-permissions";
    static final String PARTICIPANTS = "/api/meeting/" + ROOM + "/participants";
    static final ThreadLocal<Long> actor = ThreadLocal.withInitial(() -> 1L);
    final String owner = "m" + UUID.randomUUID().toString().replace("-", "");
    final Path bin = Path.of(System.getenv("MODERATION_TEST_PG_BIN"));
    AnnotationConfigApplicationContext ctx;
    JdbcTemplate jdbc;
    ModerationService service;
    MockMvc mvc;
    boolean started;
    final UsernamePasswordAuthenticationToken admin = UsernamePasswordAuthenticationToken.authenticated(
        "moderator@example.invalid", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

    @Configuration @EnableTransactionManagement static class Transactions {}

    void pg(String tool, String... args) throws Exception {
        var cmd = new ArrayList<String>();
        cmd.add(bin.resolve(tool + (System.getProperty("os.name").startsWith("Windows") ? ".exe" : "")).toString());
        cmd.addAll(List.of(args));
        var log = temp.resolve(tool + ".log");
        var pb = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile());
        pb.environment().keySet().removeIf(k -> k.startsWith("PG"));
        var process = pb.start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            fail(tool + " timed out");
        }
        assertEquals(0, process.exitValue(), () -> {
            try { return Files.readString(log); } catch (Exception e) { return tool + " failed"; }
        });
    }

    @BeforeAll void setup() throws Exception {
        String data = temp.resolve("pgdata").toString();
        String password = UUID.randomUUID().toString();
        Path pass = Files.writeString(temp.resolve("test-pw"), password + System.lineSeparator());
        pg("initdb", "-D", data, "-U", owner, "--auth=scram-sha-256", "--encoding=UTF8",
           "--locale=C", "--pwfile=" + pass);
        Files.delete(pass);
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        pg("pg_ctl", "start", "-w", "-D", data, "-l", temp.resolve("server.log").toString(),
            "-o", "-h 127.0.0.1 -p " + port + " -c cluster_name=" + owner);
        started = true;
        var ds = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + port + "/postgres", owner, password);
        jdbc = new JdbcTemplate(ds);
        assertEquals(owner, jdbc.queryForObject("show cluster_name", String.class));
        jdbc.execute("create table users(id bigint primary key,current_meeting_id text,account_status text default 'ACTIVE', name text, email text, password text, last_login timestamp, google_id text, meshy_task_id text)");
        jdbc.execute("create table meetings(meeting_id varchar(255) unique not null,status text,host_email text,participant_emails text)");
        jdbc.execute("create table account_deletion_requests(id bigint primary key,user_id bigint references users(id) on delete set null,status text)");
        jdbc.execute("""
            create table account_deletion_sessions(token_hash text primary key,user_id bigint references users(id) on delete cascade,
                authenticated_at timestamptz,expires_at timestamptz,scope text,request_epoch bigint,revoked_at timestamptz)
            """);
        try (var in = getClass().getResourceAsStream("/db/moderation/V20261119_01__participant_moderation.sql")) {
            assertNotNull(in);
            jdbc.execute(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        var guard = mock(AuthenticatedRouteGuard.class);
        try (var in = getClass().getResourceAsStream("/db/moderation/V20261126_01__photon_meeting_identity.sql")) {
            assertNotNull(in);
            jdbc.execute(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        when(guard.enabled()).thenReturn(true);
        when(guard.currentUserId()).thenAnswer(i -> actor.get());
        ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
            "synthetic", Map.of("nukleus.moderation.enabled", true)));
        ctx.register(Transactions.class);
        ctx.registerBean("transactionManager", DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(ds));
        ctx.registerBean(ModerationService.class, () -> new ModerationService(jdbc, guard));
        ctx.refresh();
        service = ctx.getBean(ModerationService.class);
        var adminTokens = mock(com.nukleus.vrmeeting.security.JwtUtil.class);
        when(adminTokens.hasExternalSigningKey()).thenReturn(true);
        mvc = MockMvcBuilders.standaloneSetup(new ParticipantModerationController(service), new AdminReportController(service, adminTokens))
            .setControllerAdvice(new ModerationErrors()).build();
    }

    @BeforeEach void seed() {
        actor.set(1L);
        jdbc.execute("truncate table users, meetings restart identity cascade");
        jdbc.update("insert into meetings values (?, 'ACTIVE')", ROOM);
        for (long id = 1; id <= 4; id++) {
            jdbc.update("insert into users(id,current_meeting_id) values (?,?)", id, ROOM);
            // The fourth user has no verified attendance even though their current room field matches.
            if (id < 4) { actor.set(id); service.recordVerifiedJoin(ROOM, id); }
        }
        actor.set(1L);
    }


    private final PhotonSettings photonConfig=new PhotonSettings(UUID.randomUUID(),UUID.randomUUID(),"eu","stage-1",
            "test-fusion-wire","test-voice-wire","0",
            UUID.randomUUID().toString(),UUID.randomUUID().toString(),0,false,0);
    private final com.fasterxml.jackson.databind.ObjectMapper json=new com.fasterxml.jackson.databind.ObjectMapper();
    private String session(long user) {
        String raw="nv1_"+Base64.getUrlEncoder().withoutPadding().encodeToString(
                UUID.randomUUID().toString().substring(0,32).getBytes(StandardCharsets.US_ASCII));
        jdbc.update("""
            insert into account_deletion_sessions(token_hash,user_id,authenticated_at,expires_at,scope,request_epoch)
            values (?,?,now(),now()+interval '1 hour','FULL',0)
            """,JdbcSessionAuthority.digest(raw),user);
        return "Bearer "+raw;
    }

    @Test void photonCredentialsAreBoundToUserMeetingAudienceAndSingleAdmission() throws Exception {
        var p=new PhotonIdentityService(jdbc,service,photonConfig);
        String bearer=session(1), outsider=session(4);
        assertThrows(AccountDeletionException.class,()->p.ticket(UUID.fromString(ROOM),"voice",outsider));
        actor.set(4L);
        assertThrows(AccountDeletionException.class,()->p.roster(UUID.fromString(ROOM),outsider));
        actor.set(1L);
        var t=p.ticket(UUID.fromString(ROOM),"fusion",bearer);
        assertTrue(p.redeem("voice",t.ticket()).isEmpty());
        assertTrue(p.roster(UUID.fromString(ROOM),bearer).isEmpty());
        var a=p.redeem("fusion",t.ticket()).orElseThrow();
        assertTrue(p.redeem("fusion",t.ticket()).isEmpty());
        assertFalse(p.admit("fusion",a.id(),a.proof(),"wrong-room",null));
        assertFalse(p.admit("fusion",a.id(),UUID.randomUUID().toString(),t.roomName(),null));
        try(var pool=Executors.newFixedThreadPool(4)) {
            List<Callable<Boolean>> calls=Collections.nCopies(4,()->p.admit("fusion",a.id(),a.proof(),t.roomName(),null));
            int accepted=0;
            for(var result:pool.invokeAll(calls)) if(result.get()) accepted++;
            assertEquals(1,accepted);
        }
        assertEquals(a.id(),p.roster(UUID.fromString(ROOM),bearer).get(0).photonUserId());
        var newer=p.ticket(UUID.fromString(ROOM),"fusion",bearer);
        assertTrue(p.roster(UUID.fromString(ROOM),bearer).isEmpty());
        var b=p.redeem("fusion",newer.ticket()).orElseThrow();
        assertTrue(p.admit("fusion",b.id(),b.proof(),newer.roomName(),null));
        p.leave("fusion",a.id(),t.roomName());
        assertEquals(b.id(),p.roster(UUID.fromString(ROOM),bearer).get(0).photonUserId());
        jdbc.update("update users set current_meeting_id=null where id=1");
        jdbc.update("update users set current_meeting_id=? where id=1",ROOM);
        assertTrue(p.roster(UUID.fromString(ROOM),bearer).isEmpty());
    }

    @Test void photonVoiceAndFusionRequireSeparateVerifiedHooksAndLiveSession() throws Exception {
        var p=new PhotonIdentityService(jdbc,service,photonConfig);
        var hooks=new PhotonCallbackController(p,photonConfig);
        var api=MockMvcBuilders.standaloneSetup(new PhotonClientController(p),hooks,new ParticipantModerationController(service))
                .setControllerAdvice(new ModerationErrors()).build();
        var room=UUID.fromString(ROOM);
        String bearer=session(1), observer=session(2);
        var t=p.ticket(room,"voice",bearer);
        var authResult=api.perform(post("/api/photon/voice/auth").contentType("application/json")
            .content(json.writeValueAsBytes(Map.of("ticket",t.ticket(),"UserId","bogus"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.ResultCode").value(1))
            .andReturn().getResponse().getContentAsString();
        var auth=json.readTree(authResult);
        UUID alias=UUID.fromString(auth.path("UserId").asText());
        var body=json.createObjectNode().put("Type","BeforeJoin").put("AppId",photonConfig.voiceApp.toString())
            .put("Region","EU").put("AppVersion","test-voice-wire").put("GameId",t.roomName()).put("UserId",alias.toString());
        body.set("AuthCookie",auth.get("AuthCookie"));
        var before="/api/photon/voice/before-join";
        api.perform(post(before).contentType("application/json").content(body.toString()))
            .andExpect(jsonPath("$.ResultCode").value(1));
        api.perform(post(before).header("X-SecretKey",photonConfig.voiceSecret).contentType("application/json")
            .content(body.toString())).andExpect(jsonPath("$.ResultCode").value(0));
        assertTrue(p.roster(room,bearer).isEmpty());
        body.put("Type","Join").put("ActorNr",7);
        api.perform(post("/api/photon/voice/join").header("X-SecretKey",photonConfig.voiceSecret)
            .contentType("application/json").content(body.toString())).andExpect(jsonPath("$.ResultCode").value(0));
        var fusion=p.ticket(room,"fusion",bearer);
        var f=p.redeem("fusion",fusion.ticket()).orElseThrow();
        var game=json.createObjectNode().put("UserId",f.id().toString()).put("AppId",photonConfig.fusionApp.toString())
                .put("GameId","0:eu:"+fusion.roomName());
        game.putObject("AuthCookie").put("proof",f.proof());
        api.perform(post("/api/photon/fusion/game/join").header("X-SecretKey",photonConfig.voiceSecret)
            .contentType("application/json").content(game.toString())).andExpect(status().isBadRequest());
        api.perform(post("/api/photon/fusion/game/join").header("X-SecretKey",photonConfig.fusionSecret)
            .contentType("application/json").content(game.toString())).andExpect(status().isOk());
        actor.set(2L);
        assertEquals(List.of(1L,1L),p.roster(room,observer).stream().map(PhotonIdentityService.Binding::userId).toList());
        assertEquals(7,p.roster(room,observer).get(1).voiceActorNumber());
        api.perform(get(VOICE)).andExpect(header().string("Cache-Control","no-store")).andExpect(header().string("Vary","Authorization"));
        actor.set(1L);
        p.logout(bearer);
        actor.set(2L);
        assertTrue(p.roster(room,observer).isEmpty());
    }

    @Test void membersCanHostAndJoinFusionWhileVoiceStaysWithOneTestAccount() throws Exception {
        var cfg = new PhotonSettings(photonConfig.fusionApp, photonConfig.voiceApp, "asia", "nv-1",
                "nv-1", "", "testCloud", photonConfig.fusionSecret, photonConfig.voiceSecret, 3, true, 0);
        var p = new PhotonIdentityService(jdbc, service, cfg);
        var api = MockMvcBuilders.standaloneSetup(new PhotonClientController(p), new PhotonCallbackController(p,cfg))
                .setControllerAdvice(new ModerationErrors()).build();
        String url = "/api/meeting/" + ROOM + "/photon/tickets";
        String expectedRoom = "nv-fusion-" + ROOM;
        var meeting = UUID.fromString(ROOM);
        for (long user : List.of(1L, 2L)) {
            actor.set(user);
            String bearer = session(user);
            var issued = api.perform(post(url).header("Authorization",bearer).contentType("application/json")
                    .content("{\"channel\":\"fusion\"}")).andExpect(status().isCreated())
                    .andExpect(jsonPath("$.roomName").value(expectedRoom)).andReturn().getResponse();
            String ticket = json.readTree(issued.getContentAsString()).path("ticket").asText();
            assertTrue(p.redeem("voice",ticket).isEmpty());
            var redeemed = api.perform(post("/api/photon/fusion/auth").contentType("application/json")
                    .content(json.writeValueAsBytes(Map.of("ticket",ticket)))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.ResultCode").value(1)).andReturn().getResponse();
            var auth = json.readTree(redeemed.getContentAsString());
            var hook = json.createObjectNode().put("UserId",auth.path("UserId").asText())
                    .put("AppId",cfg.fusionApp.toString()).put("GameId","testCloud:ASIA:" + expectedRoom);
            hook.set("AuthCookie",auth.path("AuthCookie"));
            String event = user == 1 ? "create" : "join";
            if (user == 1) hook.put("RoomName",expectedRoom).put("Cloud","testCloud")
                    .put("AppVersion","nv-1").put("Region","asia");
            api.perform(post("/api/photon/fusion/game/" + event).header("X-SecretKey",cfg.fusionSecret)
                    .contentType("application/json").content(hook.toString())).andExpect(status().isOk());
            api.perform(post(url).header("Authorization",bearer).contentType("application/json")
                    .content("{\"channel\":\"voice\"}")).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("PHOTON_TEST_ACCOUNT_REQUIRED"));
            assertTrue(p.redeem("fusion",ticket).isEmpty());
        }
        actor.set(2L);
        assertEquals(List.of(1L,2L), p.roster(meeting,session(2)).stream()
                .map(PhotonIdentityService.Binding::userId).toList());
        actor.set(3L);
        var voice = p.ticket(meeting,"voice",session(3));
        assertTrue(p.redeem("voice",voice.ticket()).isPresent());
        actor.set(4L);
        var denied = assertThrows(AccountDeletionException.class, () -> p.ticket(meeting,"fusion",session(4)));
        assertEquals("ACTIVE_MEMBERSHIP_REQUIRED",denied.getCode());
    }

    @Test void pinnedVoicePairRequiresCurrentMembershipAndRechecksBothIdsAtEveryStage() {
        var room = UUID.fromString(ROOM);
        String voiceRoom = PhotonSettings.room(ROOM, "voice");
        var cfg = new PhotonSettings(photonConfig.fusionApp, photonConfig.voiceApp, "asia", "nv-1",
                "verified_F", "verified_V", "testCloud", photonConfig.fusionSecret, photonConfig.voiceSecret, 1, true, 2);
        var pair = new PhotonIdentityService(jdbc, service, cfg);
        var wider = new PhotonIdentityService(jdbc, service, photonConfig);
        actor.set(1L);
        String host = session(1);
        var creator = pair.redeem("voice", pair.ticket(room, "voice", host).ticket()).orElseThrow();
        assertTrue(pair.admit("voice", creator.id(), creator.proof(), voiceRoom, 1));
        actor.set(2L);
        String guest = session(2);
        var joiner = pair.redeem("voice", pair.ticket(room, "voice", guest).ticket()).orElseThrow();
        assertTrue(pair.admit("voice", joiner.id(), joiner.proof(), voiceRoom, null));
        assertTrue(pair.bindVoiceActor(joiner.id(), voiceRoom, 2));
        assertEquals(List.of(1L,2L), pair.roster(room,guest).stream().map(PhotonIdentityService.Binding::userId).toList());
        assertTrue(service.voicePermissions(ROOM).contains(1L));
        actor.set(1L);
        service.setBlocked(2,true);
        assertFalse(service.voicePermissions(ROOM).contains(2L));
        actor.set(2L);
        assertFalse(service.voicePermissions(ROOM).contains(1L));
        var reconnect = pair.redeem("voice", pair.ticket(room, "voice", guest).ticket()).orElseThrow();
        assertFalse(pair.bindVoiceActor(joiner.id(), voiceRoom, 2));
        assertTrue(pair.admit("voice", reconnect.id(), reconnect.proof(), voiceRoom, null));
        assertTrue(pair.bindVoiceActor(reconnect.id(), voiceRoom, 3));
        assertFalse(service.voicePermissions(ROOM).contains(1L));
        actor.set(1L);
        service.setBlocked(2,false);
        assertTrue(service.voicePermissions(ROOM).contains(2L));
        actor.set(2L);
        assertTrue(service.voicePermissions(ROOM).contains(1L));

        actor.set(3L);
        String third = session(3);
        var denied = assertThrows(AccountDeletionException.class, () -> pair.ticket(room,"voice",third));
        assertEquals("PHOTON_TEST_ACCOUNT_REQUIRED", denied.getCode());
        assertNotNull(pair.ticket(room, "fusion", third));
        var prior = wider.ticket(room, "voice", third);
        assertTrue(pair.redeem("voice", prior.ticket()).isEmpty());
        var grant = wider.redeem("voice", prior.ticket()).orElseThrow();
        assertFalse(pair.admit("voice", grant.id(), grant.proof(), voiceRoom, null));
        assertTrue(wider.admit("voice", grant.id(), grant.proof(), voiceRoom, null));
        assertFalse(pair.bindVoiceActor(grant.id(), voiceRoom, 4));
        assertTrue(wider.bindVoiceActor(grant.id(), voiceRoom, 4));
        actor.set(1L);
        assertEquals(List.of(1L,2L), pair.roster(room,host).stream().map(PhotonIdentityService.Binding::userId).toList());
        jdbc.update("update users set current_meeting_id=null where id=2");
        actor.set(2L);
        assertEquals("ACTIVE_MEMBERSHIP_REQUIRED", assertThrows(AccountDeletionException.class,
                () -> pair.ticket(room,"voice",guest)).getCode());
    }

    @Test void expiredTicketsSessionsEpochAndBlockedOrPendingPeersFailClosed() {
        var p=new PhotonIdentityService(jdbc,service,photonConfig);
        var room=UUID.fromString(ROOM);
        String first=session(1), observer=session(2);
        var t=p.ticket(room,"fusion",first);
        jdbc.update("update photon_meeting_connections set redeem_by=now()-interval '1 second'");
        assertTrue(p.redeem("fusion",t.ticket()).isEmpty());
        var fresh=p.ticket(room,"fusion",first);
        var a=p.redeem("fusion",fresh.ticket()).orElseThrow();
        assertTrue(p.admit("fusion",a.id(),a.proof(),fresh.roomName(),null));
        actor.set(2L);
        jdbc.update("update users set account_status='BLOCKED' where id=1");
        assertTrue(p.roster(room,observer).isEmpty());
        assertEquals(List.of(3L),service.voicePermissions(ROOM));
        jdbc.update("update users set account_status='ACTIVE' where id=1");
        jdbc.update("insert into account_deletion_requests values (1,1,'PENDING')");
        assertTrue(p.roster(room,observer).isEmpty());
        assertEquals(List.of(3L),service.voicePermissions(ROOM));
        jdbc.update("update account_deletion_requests set status='CANCELLED'");
        assertTrue(p.roster(room,observer).isEmpty());
        jdbc.update("update account_deletion_sessions set expires_at=now() where user_id=2");
        assertThrows(AccountDeletionException.class,()->p.roster(room,observer));
    }


    @Test void creatorCallbacksPinTheShardAndAReusedVoiceActorHasANewIdentity() {
        var p=new PhotonIdentityService(jdbc,service,photonConfig);
        var hooks=new PhotonCallbackController(p,photonConfig);
        var room=UUID.fromString(ROOM);
        String first=session(1), second=session(2);
        var t=p.ticket(room,"fusion",first);
        var grant=p.redeem("fusion",t.ticket()).orElseThrow();
        var b=json.createObjectNode().put("UserId",grant.id().toString())
                .put("AppId",photonConfig.fusionApp.toString()).put("GameId","0:eu:"+t.roomName())
                .put("RoomName",t.roomName()).put("Cloud","0").put("Region","eu").put("AppVersion","other");
        b.putObject("AuthCookie").put("proof",grant.proof());
        assertEquals(400,hooks.fusion("create",photonConfig.fusionSecret,b).getStatusCode().value());
        b.put("AppVersion","test-voice-wire");
        assertEquals(400,hooks.fusion("create",photonConfig.fusionSecret,b).getStatusCode().value());
        b.put("AppVersion","test-fusion-wire");
        assertEquals(200,hooks.fusion("create",photonConfig.fusionSecret,b).getStatusCode().value());
        var v=p.ticket(room,"voice",first);
        var old=p.redeem("voice",v.ticket()).orElseThrow();
        b.put("UserId",old.id().toString()).put("AppId",photonConfig.voiceApp.toString())
            .put("Type","Create").put("GameId",v.roomName()).put("ActorNr",1);
        b.putObject("AuthCookie").put("proof",old.proof());
        assertEquals(Map.of("ResultCode",1,"Message","Denied"),hooks.voice("create",photonConfig.voiceSecret,b).getBody());
        b.put("AppVersion","test-voice-wire");
        assertEquals(Map.of("ResultCode",0),hooks.voice("create",photonConfig.voiceSecret,b).getBody());
        b.put("Type","Leave");
        assertEquals(Map.of("ResultCode",0),hooks.voice("leave",photonConfig.voiceSecret,b).getBody());
        actor.set(2L);
        var v2=p.ticket(room,"voice",second);
        var newer=p.redeem("voice",v2.ticket()).orElseThrow();
        assertTrue(p.admit("voice",newer.id(),newer.proof(),v2.roomName(),1));
        assertFalse(p.bindVoiceActor(old.id(),v.roomName(),1));
        assertTrue(p.roster(room,second).stream().anyMatch(binding->binding.photonUserId().equals(newer.id())
            && binding.userId()==2 && binding.voiceActorNumber()==1));
        assertTrue(p.roster(room,second).stream().noneMatch(binding->binding.photonUserId().equals(old.id())));
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void probeUsesOnlyTestAccountEvidenceAndAlwaysDeniesUnpinnedChannels(
            org.springframework.boot.test.system.CapturedOutput output) {
        var cfg = new PhotonSettings(photonConfig.fusionApp, photonConfig.voiceApp, "asia", "nv-1",
                "", "", "", photonConfig.fusionSecret, photonConfig.voiceSecret, 1, false, 0);
        var p = new PhotonIdentityService(jdbc, service, cfg);
        var hooks = new PhotonCallbackController(p, cfg);
        var meeting = UUID.fromString(ROOM);
        String bearer = session(1);
        String other = session(2);
        actor.set(2L);
        assertThrows(AccountDeletionException.class, () -> p.ticket(meeting,"fusion",other));
        actor.set(1L);
        var ticket = p.ticket(meeting,"fusion",bearer);
        var grant = p.redeem("fusion",ticket.ticket()).orElseThrow();
        var body = json.createObjectNode().put("AppId",cfg.fusionApp.toString()).put("Region","asia")
                .put("AppVersion","nv-1_F").put("Cloud","sample").put("RoomName",ticket.roomName())
                .put("GameId","sample:asia:"+ticket.roomName()).put("UserId",grant.id().toString());
        body.putObject("AuthCookie").put("proof", "incorrect");
        assertEquals(400,hooks.fusion("create",cfg.fusionSecret,body).getStatusCode().value());
        body.putObject("AuthCookie").put("proof",grant.proof());
        assertEquals(400,hooks.fusion("create",cfg.voiceSecret,body).getStatusCode().value());
        assertEquals(400,hooks.fusion("join",cfg.fusionSecret,body).getStatusCode().value());
        assertFalse(output.getAll().contains("channel=fusion region=asia wireVersion="));
        assertEquals(400,hooks.fusion("create",cfg.fusionSecret,body).getStatusCode().value());
        assertEquals(400,hooks.fusion("create",cfg.fusionSecret,body).getStatusCode().value());
        String fusionRecord = "channel=fusion region=asia wireVersion=nv-1_F cloud=sample gameCloud=sample";
        assertTrue(output.getAll().contains(fusionRecord));
        assertEquals(output.getAll().indexOf(fusionRecord), output.getAll().lastIndexOf(fusionRecord));
        assertTrue(p.redeem("fusion",ticket.ticket()).isEmpty());
        assertTrue(p.roster(meeting,bearer).isEmpty());

        var secondPhase = new PhotonSettings(cfg.fusionApp, cfg.voiceApp, "asia", "nv-1",
                "nv-1_F", "", "sample", cfg.fusionSecret, cfg.voiceSecret, 1, false, 0);
        var phaseService = new PhotonIdentityService(jdbc, service, secondPhase);
        var phaseHooks = new PhotonCallbackController(phaseService, secondPhase);
        var fresh = phaseService.ticket(meeting,"fusion",bearer);
        var freshGrant = phaseService.redeem("fusion", fresh.ticket()).orElseThrow();
        body.put("UserId",freshGrant.id().toString());
        body.putObject("AuthCookie").put("proof",freshGrant.proof());
        body.put("AppVersion","wrong");
        assertEquals(400,phaseHooks.fusion("create",cfg.fusionSecret,body).getStatusCode().value());
        body.put("AppVersion","nv-1_F");
        body.put("GameId","SAMPLE:ASIA:"+fresh.roomName());
        assertEquals(400,phaseHooks.fusion("create",cfg.fusionSecret,body).getStatusCode().value());
        body.put("GameId","sample:us:"+fresh.roomName());
        assertEquals(400,phaseHooks.fusion("create",cfg.fusionSecret,body).getStatusCode().value());
        body.put("GameId","sample:ASIA:"+fresh.roomName()+"x");
        assertEquals(400,phaseHooks.fusion("create",cfg.fusionSecret,body).getStatusCode().value());
        body.put("GameId","sample:ASIA:"+fresh.roomName());
        assertEquals(200,phaseHooks.fusion("create",cfg.fusionSecret,body).getStatusCode().value());

        var voice = phaseService.ticket(meeting,"voice",bearer);
        var voiceGrant = phaseService.redeem("voice",voice.ticket()).orElseThrow();
        body.put("Type","Create").put("ActorNr",1).put("GameId",voice.roomName())
                .put("AppVersion","nv-1_V").put("AppId",cfg.voiceApp.toString())
                .put("UserId",voiceGrant.id().toString());
        var denied = Map.of("ResultCode",1,"Message","Denied");
        assertEquals(denied,phaseHooks.voice("create",null,body).getBody());
        assertEquals(denied,phaseHooks.voice("create",cfg.fusionSecret,body).getBody());
        body.put("Type","Load");
        assertEquals(denied,phaseHooks.voice("create",cfg.voiceSecret,body).getBody());
        body.put("Type","Create").remove("AuthCookie");
        assertEquals(denied,phaseHooks.voice("create",cfg.voiceSecret,body).getBody());
        assertEquals(denied,phaseHooks.voice("create",cfg.voiceSecret,body).getBody());
        for (String reason : List.of("provider_header_missing","provider_auth","room_load","auth_cookie_missing")) {
            String record = "Photon probe denied channel=voice event=create reason=" + reason;
            assertTrue(output.getAll().contains(record));
            assertEquals(output.getAll().indexOf(record), output.getAll().lastIndexOf(record));
        }
        assertFalse(output.getAll().contains("channel=voice region=asia wireVersion="));
        body.putObject("AuthCookie").put("proof",voiceGrant.proof());
        assertEquals(denied,phaseHooks.voice("create",cfg.voiceSecret,body).getBody());
        assertTrue(output.getAll().contains("channel=voice region=asia wireVersion=nv-1_V"));
        assertEquals(List.of("fusion"),phaseService.roster(meeting,bearer).stream()
                .map(PhotonIdentityService.Binding::channel).toList());
        assertFalse(output.getAll().contains(voiceGrant.proof()));
        assertFalse(output.getAll().contains(voice.ticket()));

        body.put("AppId", cfg.fusionApp.toString()).put("UserId",freshGrant.id().toString())
                .put("GameId","sample:aSiA:"+fresh.roomName());
        assertEquals(200,phaseHooks.fusion("leave",cfg.fusionSecret,body).getStatusCode().value());
        assertTrue(phaseService.roster(meeting,bearer).isEmpty());
        var joinTicket = phaseService.ticket(meeting,"fusion",bearer);
        var joinGrant = phaseService.redeem("fusion",joinTicket.ticket()).orElseThrow();
        body.put("UserId",joinGrant.id().toString());
        body.putObject("AuthCookie").put("proof",joinGrant.proof());
        assertEquals(200,phaseHooks.fusion("join",cfg.fusionSecret,body).getStatusCode().value());
        assertEquals(400,phaseHooks.fusion("join",cfg.fusionSecret,body).getStatusCode().value());
        assertTrue(output.getAll().contains("event=create reason=game_format_or_region"));
        assertTrue(output.getAll().contains("event=join reason=grant_or_membership"));
        assertFalse(output.getAll().contains(joinGrant.proof()));
        assertFalse(output.getAll().contains(joinTicket.ticket()));
    }

    @AfterAll void shutdown() throws Exception {
        if (ctx != null) ctx.close();
        if (started) pg("pg_ctl", "stop", "-w", "-D", temp.resolve("pgdata").toString(), "-m", "fast");
        actor.remove();
    }

    String submission(long target) {
        return "{\"meetingId\":\"" + ROOM + "\",\"targetUserId\":" + target +
            ",\"reason\":\"Harassment\",\"comment\":\"Synthetic example\",\"reporterId\":3}";
    }

    @Test void sameNameParticipantsCanBeReportedAndBlockedBySelectedRowId() throws Exception {
        jdbc.update("update users set name='Alex',email='private@example.invalid' where id in (2,3)");
        var response = mvc.perform(get(PARTICIPANTS))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
            .andExpect(header().string("Vary","Authorization"))
            .andExpect(content().json("""
                {"participants":[{"userId":2,"displayName":"Alex"},{"userId":3,"displayName":"Alex"}]}
                """, true)).andReturn().getResponse();
        long selected = json.readTree(response.getContentAsString()).at("/participants/1/userId").longValue();
        var receipt = mvc.perform(post("/reports").contentType("application/json").content(submission(selected)))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("RECEIVED")).andReturn().getResponse();
        long reportId = json.readTree(receipt.getContentAsString()).get("reportId").longValue();
        mvc.perform(get("/api/admin/reports").principal(admin)).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].reportId").value(reportId)).andExpect(jsonPath("$[0].targetUserId").value(3));
        mvc.perform(put("/me/blocked-users/{id}", selected)).andExpect(status().isNoContent());
        mvc.perform(get("/me/blocked-users")).andExpect(content().json("{\"blockedUserIds\":[3]}", true));
        mvc.perform(get(PARTICIPANTS)).andExpect(content().json(response.getContentAsString(), true));
        mvc.perform(delete("/me/blocked-users/{id}", selected)).andExpect(status().isNoContent());
        mvc.perform(get("/me/blocked-users")).andExpect(content().json("{\"blockedUserIds\":[]}", true));
    }

    @Test void rosterRequiresCurrentVerifiedMembershipAndSeparatesRooms() throws Exception {
        String other = UUID.randomUUID().toString();
        String otherRoster = "/api/meeting/" + other + "/participants";
        jdbc.update("insert into meetings(meeting_id,status) values (?,'ACTIVE')", other);
        jdbc.update("update users set current_meeting_id=? where id=2", other);
        actor.set(2L);
        service.recordVerifiedJoin(other, 2);
        mvc.perform(get(PARTICIPANTS)).andExpect(status().isForbidden());
        mvc.perform(get(otherRoster)).andExpect(status().isOk()).andExpect(content().json("{\"participants\":[]}", true));
        actor.set(1L);
        mvc.perform(get(otherRoster)).andExpect(status().isForbidden());
        mvc.perform(get(PARTICIPANTS)).andExpect(content().json("""
            {"participants":[{"userId":3,"displayName":"Participant"}]}
            """, true));
        actor.set(4L); // This account has current_meeting_id but no verified attendance.
        mvc.perform(get(PARTICIPANTS)).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("ACTIVE_MEMBERSHIP_REQUIRED"));
        actor.set(1L);
        jdbc.update("update meetings set status='ENDED' where meeting_id=?", ROOM);
        mvc.perform(get(PARTICIPANTS)).andExpect(status().isForbidden());
    }

    @Test void rosterExcludesBlockedAndPendingAccountsAndHandlesAnEmptyList() throws Exception {
        jdbc.update("update users set account_status='BLOCKED' where id=2");
        jdbc.update("insert into account_deletion_requests(id,user_id,status) values (9,3,'PENDING')");
        mvc.perform(get(PARTICIPANTS)).andExpect(status().isOk()).andExpect(content().json("{\"participants\":[]}", true));
        actor.set(2L);
        mvc.perform(get(PARTICIPANTS)).andExpect(status().isForbidden());
        actor.set(3L);
        mvc.perform(get(PARTICIPANTS)).andExpect(status().isForbidden());
    }

    @Test void moderatorSeesReceiptAndReviewsWithoutChangingAccountStanding() throws Exception {
        jdbc.update("update meetings set status='ENDED'");
        var r = mvc.perform(post("/reports").contentType("application/json").content(submission(2)))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("RECEIVED")).andReturn();
        long id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.getResponse().getContentAsString())
            .get("reportId").asLong();
        mvc.perform(get("/api/admin/reports").principal(admin)).andExpect(status().isOk())
            .andExpect(jsonPath("$[0].reportId").value((int) id)).andExpect(jsonPath("$[0].reporterId").value(1));
        for (int retry = 0; retry < 2; retry++)
            mvc.perform(patch("/api/admin/reports/" + id).principal(admin).contentType("application/json")
                .content("{\"status\":\"RESOLVED\"}")).andExpect(status().isOk());
        mvc.perform(patch("/api/admin/reports/" + id).principal(admin).contentType("application/json")
            .content("{\"status\":\"DISMISSED\"}")).andExpect(status().isConflict());
        assertEquals(admin.getName(), jdbc.queryForObject("select reviewed_by from user_reports", String.class));
        assertEquals("ACTIVE", jdbc.queryForObject("select account_status from users where id=2", String.class));
        mvc.perform(get("/api/admin/reports")).andExpect(status().isForbidden());
    }

    @Test void adminPagesIncludeCurrentReporterAndTargetEmails() throws Exception {
        jdbc.update("update users set email=? where id=1", "reporter@example.invalid");
        jdbc.update("update users set email=? where id=2", "target@example.invalid");
        var older = service.report(ROOM, 2, "Harassment", null);
        actor.set(3L);
        var newer = service.report(ROOM, 1, "Spam", "Synthetic example");
        jdbc.update("update users set email=? where id=1", "updated@example.invalid");

        mvc.perform(get("/api/admin/reports").param("limit", "50").principal(admin))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[0].reportId").value(newer.reportId()))
            .andExpect(jsonPath("$[0].reporterId").value(3))
            .andExpect(jsonPath("$[0].reporterEmail").value(org.hamcrest.Matchers.nullValue()))
            .andExpect(jsonPath("$[0].targetUserId").value(1))
            .andExpect(jsonPath("$[0].targetUserEmail").value("updated@example.invalid"));
        mvc.perform(get("/api/admin/reports").param("limit", "1")
                .param("beforeId", Long.toString(newer.reportId())).principal(admin))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].reportId").value(older.reportId()))
            .andExpect(jsonPath("$[0].reporterId").value(1))
            .andExpect(jsonPath("$[0].reporterEmail").value("updated@example.invalid"))
            .andExpect(jsonPath("$[0].targetUserId").value(2))
            .andExpect(jsonPath("$[0].targetUserEmail").value("target@example.invalid"));
    }

    @Test void participantReceiptsAndDeniedAdminRequestsExcludeUserEmails() throws Exception {
        jdbc.update("update users set email=? where id=1", "reporter@example.invalid");
        jdbc.update("update users set email=? where id=2", "target@example.invalid");
        mvc.perform(post("/reports").contentType("application/json").content(submission(2)))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.reporterEmail").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.targetUserEmail").doesNotHaveJsonPath());
        var participant = UsernamePasswordAuthenticationToken.authenticated("participant", null,
            List.of(new SimpleGrantedAuthority("ROLE_USER")));
        for (var request : List.of(get("/api/admin/reports"), get("/api/admin/reports").principal(participant))) {
            mvc.perform(request).andExpect(status().isForbidden())
                .andExpect(content().json("{\"code\":\"ADMIN_REQUIRED\",\"message\":\"ADMIN_REQUIRED\"}", true));
        }
    }

    @Test void rejectsSelfUnverifiedMembershipAndMalformedReports() throws Exception {
        mvc.perform(post("/reports").contentType("application/json").content(submission(1)))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("SELF_TARGET"));
        mvc.perform(post("/reports").contentType("application/json").content(submission(4)))
            .andExpect(status().isForbidden());
        actor.set(4L);
        mvc.perform(post("/reports").contentType("application/json").content(submission(1)))
            .andExpect(status().isForbidden());
        mvc.perform(get(VOICE)).andExpect(status().isForbidden());
        mvc.perform(post("/reports").contentType("application/json").content("{}")).andExpect(status().isBadRequest());
        assertEquals(0, jdbc.queryForObject("select count(*) from user_reports", Integer.class));
    }

    @Test void liveMuteIsBilateralPrivateAndSurvivesRejoinAndNewSession() throws Exception {
        mvc.perform(put("/me/blocked-users/2")).andExpect(status().isNoContent());
        mvc.perform(get("/me/blocked-users")).andExpect(content().json("{\"blockedUserIds\":[2]}", true));
        assertEquals(List.of(3L), service.voicePermissions(ROOM));
        actor.set(2L);
        mvc.perform(get("/me/blocked-users")).andExpect(content().json("{\"blockedUserIds\":[]}", true));
        assertEquals(List.of(3L), service.voicePermissions(ROOM));
        actor.set(3L);
        assertEquals(List.of(1L,2L), service.voicePermissions(ROOM));
        jdbc.update("update users set current_meeting_id=null where id=1");
        actor.set(1L);
        mvc.perform(get(VOICE)).andExpect(status().isForbidden());
        jdbc.update("update users set current_meeting_id=? where id=1", ROOM);
        service.recordVerifiedJoin(ROOM, 1);
        mvc.perform(get(VOICE)).andExpect(content().json("{\"allowedUserIds\":[3]}", true));
        actor.set(2L);
        service.setBlocked(1,true);
        actor.set(1L);
        for (int retry=0; retry<2; retry++)
            mvc.perform(delete("/me/blocked-users/2")).andExpect(status().isNoContent());
        assertEquals(List.of(3L), service.voicePermissions(ROOM));
        actor.set(2L);
        service.setBlocked(1,false);
        assertEquals(List.of(1L,3L), service.voicePermissions(ROOM));
    }

    @Test void freshCredentialLoginKeepsPersonalBlockAndRevokedBearerIsDenied() throws Exception {
        var users = mock(UserRepository.class);
        var requests = mock(AccountDeletionRepository.class);
        var a = new User();
        org.springframework.test.util.ReflectionTestUtils.setField(a, "id", 1L);
        String email = "a@example.invalid";
        String password = UUID.randomUUID().toString();
        String hash = PasswordCredentials.encode(password);
        a.setEmail(email);
        a.setPassword(hash);
        when(users.findByEmailIgnoreCase(email)).thenReturn(a);
        when(users.findById(1L)).thenReturn(Optional.of(a));
        jdbc.update("update users set email=?,password=? where id=1",email,hash);
        var properties = new Phase3Properties();
        properties.setEnabled(true);
        var deletion = new AccountDeletionProperties();
        var clock = java.time.Clock.systemUTC();
        var fence = new OperationFence(jdbc.getDataSource(),properties);
        var sessions = new JdbcSessionAuthority(jdbc,users,requests,properties,fence,clock);
        var access = new PendingDeletionAccessAdapter(new EndUserIdentityAdapter(new Phase2Policy(true,true),
            sessions,users,deletion,clock),requests);
        var guard = new AuthenticatedRouteGuard(properties,access,users,null,jdbc,fence);
        var routes = new IntegrationRoutes(properties,deletion,sessions,access,fence,new com.fasterxml.jackson.databind.ObjectMapper());
        var moderated = new ModerationService(jdbc,guard);
        var photon = new PhotonIdentityService(jdbc,moderated,photonConfig);
        var secured = MockMvcBuilders.standaloneSetup(new ParticipantModerationController(moderated),
                new PhotonClientController(photon),new PhotonCallbackController(photon,photonConfig))
            .setControllerAdvice(new ModerationErrors()).addFilters((req,res,chain) -> routes.route(
                (jakarta.servlet.http.HttpServletRequest) req,(jakarta.servlet.http.HttpServletResponse) res,chain, () -> fail())).build();
        String first;
        try (var lease = fence.acquire(false)) { first = "Bearer " + sessions.login(email,password).get("accessToken"); }
        secured.perform(put("/me/blocked-users/2").header("Authorization",first)).andExpect(status().isNoContent());
        jdbc.update("update account_deletion_sessions set revoked_at=now()");
        secured.perform(get(VOICE).header("Authorization",first)).andExpect(status().isUnauthorized());
        secured.perform(get(PARTICIPANTS)).andExpect(status().isUnauthorized());
        secured.perform(get(PARTICIPANTS).header("Authorization","Bearer admin-shaped.jwt.value"))
            .andExpect(status().isUnauthorized());
        secured.perform(get(PARTICIPANTS).header("Authorization",first)).andExpect(status().isUnauthorized());
        String fresh;
        try (var lease = fence.acquire(false)) { fresh = "Bearer " + sessions.login(email,password).get("accessToken"); }
        secured.perform(get("/me/blocked-users").header("Authorization",fresh))
            .andExpect(status().isOk()).andExpect(jsonPath("$.blockedUserIds[0]").value(2));
        secured.perform(get(VOICE).header("Authorization",fresh)).andExpect(jsonPath("$.allowedUserIds[0]").value(3));
        secured.perform(get(PARTICIPANTS).header("Authorization",fresh)).andExpect(status().isOk())
            .andExpect(jsonPath("$.participants.length()").value(2));
        String ticketPath="/api/meeting/"+ROOM+"/photon/tickets";
        for (String channel : List.of("fusion","voice")) {
            secured.perform(post(ticketPath).header("Authorization",fresh).contentType("application/json")
                .content(json.writeValueAsBytes(Map.of("channel",channel))))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.channel").value(channel))
                .andExpect(jsonPath("$.roomName").value("nv-"+channel+"-"+ROOM))
                .andExpect(jsonPath("$.region").value("eu")).andExpect(jsonPath("$.appVersion").value("stage-1"))
                .andExpect(jsonPath("$.ticket").isString()).andExpect(jsonPath("$.expiresAt").exists());
        }
        var clientTicket=secured.perform(post(ticketPath).header("Authorization",fresh).contentType("application/json")
            .content("{\"channel\":\"voice\",\"userId\":4}")).andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsString();
        secured.perform(post("/api/photon/voice/auth").contentType("application/json")
            .content(json.writeValueAsBytes(Map.of("ticket",json.readTree(clientTicket).get("ticket").asText()))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.ResultCode").value(1));
        secured.perform(post(ticketPath).header("Authorization",first).contentType("application/json")
            .content("{\"channel\":\"voice\"}")).andExpect(status().isUnauthorized());
        jdbc.update("update account_deletion_sessions set scope='DELETION_ONLY'");
        secured.perform(get(VOICE).header("Authorization",fresh)).andExpect(status().isForbidden());
        secured.perform(get(PARTICIPANTS).header("Authorization",fresh)).andExpect(status().isForbidden());
        secured.perform(get("/api/meeting/"+ROOM+"/photon/bindings").header("Authorization",fresh))
            .andExpect(status().isForbidden());
    }

    @Test void deletionInventoryAcceptsReviewedCascadesAndRejectsAnUnknownUserFk() {
        var users = mock(UserRepository.class);
        var a = mock(User.class);
        when(a.getId()).thenReturn(1L);
        when(a.getEmail()).thenReturn("a@example.invalid");
        when(users.findById(1L)).thenReturn(Optional.of(a));
        var inventory = new PersonalDataInventoryAdapter(users,jdbc);
        var snapshot = PersonalDataInventoryAdapter.snapshot(a);
        inventory.requireCurrentAndUnshared(snapshot, Set.of());
        jdbc.execute("create table unexpected_fk(actor bigint references users(id) on delete cascade)");
        try {
            assertThrows(AccountDeletionException.class, () -> inventory.requireCurrentAndUnshared(snapshot,Set.of()));
        } finally {
            jdbc.execute("drop table unexpected_fk");
        }
    }

    @Test void concurrentBlockWritesCreateOneEdgeAndCascadeOnlyPersonalRows() throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Callable<Void>> writes = Collections.nCopies(8, () -> { service.setBlocked(2,true); return null; });
            for (var future : pool.invokeAll(writes)) future.get();
        }
        assertEquals(List.of(2L), service.blockedUsers());
        mvc.perform(put("/me/blocked-users/1")).andExpect(status().isBadRequest());
        mvc.perform(put("/me/blocked-users/404")).andExpect(status().isNotFound());
        service.report(ROOM, 2, "Synthetic", null);
        jdbc.update("delete from users where id=2");
        assertEquals(List.of(), service.blockedUsers());
        assertEquals(0, jdbc.queryForObject("select count(*) from user_reports", Integer.class));
        assertEquals(1, jdbc.queryForObject("select count(*) from meetings", Integer.class));
        assertEquals(List.of(3L), service.voicePermissions(ROOM));
    }
}
