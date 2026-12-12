package ca.nordencapital.masterdb.auth.login;

import ca.nordencapital.masterdb.auth.user.User;
import ca.nordencapital.masterdb.auth.user.UserRepository;
import ca.nordencapital.masterdb.crypto.SecretCipher;
import ca.nordencapital.masterdb.web.security.LoginRateLimiter;
import ca.nordencapital.testsupport.MutableClock;
import ca.nordencapital.testsupport.TestDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Settings: each user's own look (General) and their sign-in days (Account). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(MutableClock.Config.class)
class PreferencesFlowTest {

    static final Instant T0 = Instant.parse("2026-11-06T12:00:07Z");
    static final String PASSWORD = "correct-horse-battery-staple";
    static final String OWNER = "owner@example.com";
    static final String MEMBER = "jane@example.com";
    static final String PREFS = "/api/v1/account/preferences";
    static final String FULL = "{\"version\":1,\"theme\":\"dark\",\"template\":\"ocean-breeze\",\"accent\":\"#B44\","
            + "\"customAccents\":[\"#b4461f\",\"#B4461F\",\"123456\"],\"shape\":\"pill\",\"font\":\"dm-sans\","
            + "\"textSize\":\"lg\",\"density\":\"compact\",\"reduceMotion\":true,\"activeMarker\":true,"
            + "\"menuOpenOnHover\":true,\"stickyHeaders\":false,\"showTooltips\":false,\"showNavCounts\":false}";

    private static String hash;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestDatabase.register(registry);
    }

    @LocalServerPort
    int port;
    @Autowired
    UserRepository users;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    MutableClock clock;
    @Autowired
    LoginRateLimiter limiter;
    @Autowired
    LoginService loginService;
    @Autowired
    SecretCipher cipher;
    @Autowired
    JdbcTemplate jdbc;

    AuthTestClient client;
    TwoFactorFixture fixture;

    @BeforeEach
    void setUp() {
        clock.set(T0);
        limiter.clear();
        loginService.clearUnknownAccountAttempts();
        users.deleteAll();
        jdbc.update("delete from activity_log");
        if (hash == null) {
            hash = encoder.encode(PASSWORD);
        }
        users.save(User.newOwner(OWNER, "Olivia Owner", hash));
        users.save(AuthFlowTest.activeWith(MEMBER, "Jane Member", hash));
        client = new AuthTestClient(port);
        fixture = new TwoFactorFixture(users, cipher, clock, client);
        fixture.enrol(OWNER);
        fixture.enrol(MEMBER);
    }

    @AfterEach
    void tearDown() {
        users.deleteAll();
        limiter.clear();
    }

    @Test
    void defaultsUntilSavedThenOnlyMine() throws Exception {
        String owner = fixture.signIn(OWNER, PASSWORD);
        String member = fixture.signIn(MEMBER, PASSWORD);

        HttpResponse<String> first = client.send("GET", PREFS, member, null);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body()).contains("\"theme\":\"light\"", "\"template\":\"masterdb\"", "\"accent\":\"auto\"",
                "\"customAccents\":[]", "\"shape\":\"medium\"", "\"font\":\"plus-jakarta\"", "\"stickyHeaders\":true");

        // The owner saves a look: it is the owner's alone, nobody else's.
        HttpResponse<String> saved = client.send("PUT", PREFS, owner, FULL);
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        assertThat(saved.body()).contains("\"theme\":\"dark\"", "\"accent\":\"#bb4444\"",
                "\"customAccents\":[\"#b4461f\",\"#123456\"]", "\"showNavCounts\":false");
        assertThat(client.send("GET", PREFS, owner, null).body()).contains("\"template\":\"ocean-breeze\"");
        assertThat(client.send("GET", PREFS, member, null).body()).contains("\"theme\":\"light\"",
                "\"template\":\"masterdb\"");

        // /me carries each user's own look.
        assertThat(client.send("GET", "/api/v1/auth/me", owner, null).body()).contains("\"preferences\":{",
                "\"theme\":\"dark\"");
        assertThat(client.send("GET", "/api/v1/auth/me", member, null).body()).contains("\"theme\":\"light\"");

        // Left out, the saved colours stay.
        String withoutList = FULL.replaceAll(",\"customAccents\":\\[[^]]*]", "");
        assertThat(client.send("PUT", PREFS, owner, withoutList).body())
                .contains("\"customAccents\":[\"#b4461f\",\"#123456\"]");
    }

    @Test
    void badValuesAreRefusedOnePerField() throws Exception {
        String member = fixture.signIn(MEMBER, PASSWORD);
        String bad = FULL.replace("\"dark\"", "\"neon\"").replace("\"#B44\"", "\"orange\"")
                .replace("\"reduceMotion\":true", "\"reduceMotion\":\"yes\"").replace("{\"version\":1",
                        "{\"version\":1,\"sidebar\":\"lined\"");
        HttpResponse<String> res = client.send("PUT", PREFS, member, bad);
        assertThat(res.statusCode()).isEqualTo(400);
        assertThat(res.body()).contains("VALIDATION_FAILED", "\"field\":\"theme\"", "\"field\":\"accent\"",
                "\"field\":\"reduceMotion\"", "\"field\":\"sidebar\"");
        assertThat(client.send("PUT", PREFS, member, "[]").statusCode()).isEqualTo(400);
        // Nothing was saved.
        assertThat(client.send("GET", PREFS, member, null).body()).contains("\"theme\":\"light\"");
    }

    @Test
    void oldOrBrokenStoredValuesLoadAsDefaults() throws Exception {
        String member = fixture.signIn(MEMBER, PASSWORD);
        jdbc.update("update users set preferences = '{\"theme\":\"dark\",\"template\":\"atlas\",\"font\":7,"
                + "\"customAccents\":[\"zz\",\"#abc\"]}'::jsonb where email = ?", MEMBER);
        assertThat(client.send("GET", PREFS, member, null).body()).contains("\"theme\":\"dark\"",
                "\"template\":\"masterdb\"", "\"font\":\"plus-jakarta\"", "\"customAccents\":[\"#aabbcc\"]");
    }

    @Test
    void signedOutGets401() throws Exception {
        assertThat(client.send("GET", PREFS, null, null).statusCode()).isEqualTo(401);
        assertThat(client.send("GET", "/api/v1/account/sign-ins", null, null).statusCode()).isEqualTo(401);
    }

    @Test
    void signInDaysCountMyOwnTries() throws Exception {
        client.login(MEMBER, "wrong-password-1");
        fixture.signIn(MEMBER, PASSWORD);
        clock.advance(Duration.ofDays(2));
        String member = fixture.signIn(MEMBER, PASSWORD);
        fixture.signIn(OWNER, PASSWORD);

        HttpResponse<String> res = client.send("GET", "/api/v1/account/sign-ins?from=2026-01-01&to=2026-12-31",
                member, null);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        assertThat(res.body()).contains("{\"date\":\"2026-11-06\",\"ok\":1,\"failed\":1}",
                "{\"date\":\"2026-11-08\",\"ok\":1,\"failed\":0}",
                "\"totals\":{\"daysWithSignIn\":2,\"signIns\":2,\"failed\":1}", "\"last\":{\"at\":\"2026-11-08T");
        // This year by default.
        assertThat(client.send("GET", "/api/v1/account/sign-ins", member, null).body())
                .contains("\"from\":\"2026-01-01\"", "\"to\":\"2026-12-31\"");
        assertThat(client.send("GET", "/api/v1/account/sign-ins?from=2026-01-01&to=2027-06-01", member, null)
                .statusCode()).isEqualTo(400);
        assertThat(client.send("GET", "/api/v1/account/sign-ins?from=nope", member, null).statusCode())
                .isEqualTo(400);
    }
}
