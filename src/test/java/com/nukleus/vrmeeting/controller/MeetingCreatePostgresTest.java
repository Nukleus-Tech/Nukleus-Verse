package com.nukleus.vrmeeting.controller;

import com.nukleus.vrmeeting.accountdeletion.phase3.AuthenticatedRouteGuard;
import com.nukleus.vrmeeting.model.Meeting;
import com.nukleus.vrmeeting.moderation.ModerationService;
import com.nukleus.vrmeeting.repository.MeetingRepository;
import com.nukleus.vrmeeting.repository.UserRepository;
import jakarta.persistence.EntityManager;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

// Run through tools/account-deletion/Run-Phase3Tests.ps1 with -Tests MeetingCreatePostgresTest.
// Uses the runner's disposable loopback database and a separate, randomly named schema.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="ACCOUNT_DELETION_TEST_OPT_IN", matches="I_UNDERSTAND_LOCAL_SYNTHETIC_ONLY")
class MeetingCreatePostgresTest {
    private static final String A = "host-a@example.invalid";
    private static final String B = "host-b@example.invalid";
    private final String schema = "meeting_test_" + UUID.randomUUID().toString().replace("-", "");
    private final MeetingController controller = new MeetingController();
    private JdbcTemplate root, jdbc;
    private LocalContainerEntityManagerFactoryBean factory;
    private TransactionTemplate tx;

    @BeforeAll void start() {
        String url = System.getenv("ACCOUNT_DELETION_TEST_JDBC_URL");
        assertNotNull(url);
        assertTrue(url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{4,5}/nukleus_deletion_test"));
        String user = System.getenv("ACCOUNT_DELETION_TEST_DB_USER");
        String password = System.getenv("ACCOUNT_DELETION_TEST_DB_PASSWORD");
        root = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        root.execute("create schema " + schema);
        var ds = new DriverManagerDataSource(url + "?currentSchema=" + schema, user, password);
        jdbc = new JdbcTemplate(ds);
        factory = new LocalContainerEntityManagerFactoryBean();
        factory.setDataSource(ds);
        factory.setPackagesToScan("com.nukleus.vrmeeting.model");
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto","create",
            "hibernate.physical_naming_strategy","org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
        factory.afterPropertiesSet();
        tx = new TransactionTemplate(new JpaTransactionManager(factory.getObject()));
        EntityManager em = SharedEntityManagerCreator.createSharedEntityManager(factory.getObject());
        var repos = new JpaRepositoryFactory(em);
        ReflectionTestUtils.setField(controller,"meetingRepository",repos.getRepository(MeetingRepository.class));
        ReflectionTestUtils.setField(controller,"userRepository",repos.getRepository(UserRepository.class));
        ReflectionTestUtils.setField(controller,"deletionGuard",mock(AuthenticatedRouteGuard.class));
        jdbc.execute("create unique index ux_meetings_active_host on meetings(lower(host_email)) where status='ACTIVE'");
        jdbc.execute("create unique index test_active_room_code on meetings(room_code) where status='ACTIVE'");
    }

    @BeforeEach void seed() {
        jdbc.execute("truncate table meetings, users restart identity cascade");
        jdbc.update("insert into users(email) values (?),(?)", A, B);
        ReflectionTestUtils.setField(controller,"moderation",null);
    }

    @AfterAll void stop() {
        if (factory != null) factory.destroy();
        if (root != null) root.execute("drop schema if exists " + schema + " cascade");
    }

    private Map<String,Object> create(String host, String code) {
        var request = new Meeting();
        request.setHostEmail(host);
        request.setRoomCode(code);
        return tx.execute(status -> controller.createMeeting(request));
    }

    private String success(String host, String code) {
        var result = create(host,code);
        assertEquals(true,result.get("success"));
        return (String) result.get("meetingId");
    }

    private void assertCurrent(String host, String meeting) {
        assertEquals(meeting,jdbc.queryForObject(
            "select meeting_id from meetings where host_email=? and status='ACTIVE'",String.class,host));
        assertEquals(meeting,jdbc.queryForObject("select current_meeting_id from users where email=?",String.class,host));
    }

    @Test void endsBeforeInsertingEvenWhenReusingTheCode() {
        String first = success(A,"1111");
        String second = success(A,"1111");
        String third = success(A,"2222");
        assertNotEquals(first,second);
        assertEquals(2,jdbc.queryForObject("select count(*) from meetings where status='ENDED' and ended_at is not null and meeting_id in (?,?)",Integer.class,first,second));
        assertCurrent(A,third);
    }

    @Test void occupiedCodeLeavesBothMeetingsIntact() {
        String first = success(A,"1111"), other = success(B,"2222");
        assertEquals(Map.of("success",false,"message","This room code is already in use"),create(A,"2222"));
        assertCurrent(A,first);
        assertCurrent(B,other);
    }

    @Test void laterFailureRollsBackTheEndAndReplacement() {
        String first = success(A,"1111");
        var moderation = mock(ModerationService.class);
        doThrow(new IllegalStateException("synthetic failure")).when(moderation).recordVerifiedJoin(anyString(),anyLong());
        ReflectionTestUtils.setField(controller,"moderation",moderation);
        assertThrows(IllegalStateException.class, () -> create(A,"2222"));
        assertCurrent(A,first);
        assertEquals(1,jdbc.queryForObject("select count(*) from meetings",Integer.class));
        assertNull(jdbc.queryForObject("select ended_at from meetings where meeting_id=?",java.sql.Timestamp.class,first));
    }

    private List<Map<String,Object>> race(String otherHost, String otherCode) throws Exception {
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> { start.await(5,TimeUnit.SECONDS); return create(A,"3333"); });
            var two = pool.submit(() -> { start.await(5,TimeUnit.SECONDS); return create(otherHost,otherCode); });
            return List.of(one.get(10,TimeUnit.SECONDS), two.get(10,TimeUnit.SECONDS));
        }
    }

    @Test void concurrentReplacementsLeaveExactlyOneCurrentMeeting() throws Exception {
        success(A,"1111");
        for (var result : race(A,"4444")) assertEquals(true,result.get("success"));
        assertEquals(2,jdbc.queryForObject("select count(*) from meetings where status='ENDED' and ended_at is not null",Integer.class));
        assertCurrent(A,jdbc.queryForObject("select meeting_id from meetings where status='ACTIVE'",String.class));
    }

    @Test void concurrentHostsClaimingOneCodeGetOneFriendlyRejection() throws Exception {
        var responses = race(B,"3333");
        assertEquals(1,responses.stream().filter(r -> Boolean.TRUE.equals(r.get("success"))).count());
        assertTrue(responses.contains(Map.of("success",false,"message","This room code is already in use")));
        assertEquals(1,jdbc.queryForObject("select count(*) from meetings",Integer.class));
    }
}
