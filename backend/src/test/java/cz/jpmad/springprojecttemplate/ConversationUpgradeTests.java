package cz.jpmad.springprojecttemplate;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.servlet.session.cookie.secure=false")
@Testcontainers
class ConversationUpgradeTests {
    @Container static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    private static final String PASSWORD = "historical-test-password";
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID RETURNING = UUID.randomUUID();
    private static final UUID CONVERSATION = UUID.randomUUID();
    private static final UUID OLD_MESSAGE = UUID.randomUUID();
    private static final UUID GAP_MESSAGE = UUID.randomUUID();
    private static final OffsetDateTime NOW = OffsetDateTime.now(ZoneId.of("Europe/Prague")).withNano(0);
    private static final OffsetDateTime JOINED = NOW.minusDays(3);
    private static final OffsetDateTime LEFT = NOW.minusDays(2);
    private static final String MESSAGES = "/conversations/" + CONVERSATION + "/messages";

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .target("14").load().migrate();
        var legacy = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        seedV14(legacy);
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    private static void seedV14(JdbcTemplate db) {
        LocalDate start = NOW.toLocalDate().minusDays(7);
        LocalDate end = NOW.toLocalDate().plusDays(7);
        UUID sport = UUID.randomUUID(), season = UUID.randomUUID();
        UUID team = UUID.randomUUID(), teamSeason = UUID.randomUUID();
        createLegacyUser(db, OWNER, "legacy-owner");
        createLegacyUser(db, RETURNING, "legacy-returning");
        db.update("INSERT INTO sports(id,code,name) VALUES (?,'LEGACY','Legacy sport')", sport);
        db.update("INSERT INTO seasons(id,name,starts_on,ends_on) VALUES (?,'Legacy',?,?)", season, start, end);
        db.update("INSERT INTO teams(id,sport_id,name,is_club_team) VALUES (?,?,'Legacy',true)", team, sport);
        db.update("INSERT INTO team_seasons(id,team_id,season_id,display_name) VALUES (?,?,?,'Legacy')",
                teamSeason, team, season);
        for (UUID member : new UUID[]{OWNER, RETURNING}) {
            db.update("""
                    INSERT INTO coach_team_memberships(id,team_season_id,coach_user_id,valid_from)
                    VALUES (?,?,?,?)
                    """, UUID.randomUUID(), teamSeason, member, start);
        }
        db.update("INSERT INTO conversations VALUES (?,'Legacy conversation',?,?,?)",
                CONVERSATION, teamSeason, OWNER, JOINED);
        db.update("""
                INSERT INTO conversation_participants(conversation_id,user_id,joined_at,context_checked_on)
                VALUES (?,?,?,?),(?,?,?,?)
                """, CONVERSATION, OWNER, JOINED, JOINED.toLocalDate(),
                CONVERSATION, RETURNING, JOINED, JOINED.toLocalDate());
        db.update("INSERT INTO messages VALUES (?,?,?,'Before leaving',?)",
                OLD_MESSAGE, CONVERSATION, RETURNING, JOINED.plusMinutes(1));
        db.update("UPDATE conversation_participants SET left_at=? WHERE conversation_id=? AND user_id=?",
                LEFT, CONVERSATION, RETURNING);
        db.update("INSERT INTO messages VALUES (?,?,?,'During absence',?)",
                GAP_MESSAGE, CONVERSATION, OWNER, LEFT.plusMinutes(1));
    }

    private static void createLegacyUser(JdbcTemplate db, UUID id, String username) {
        UUID person = UUID.randomUUID();
        db.update("INSERT INTO persons(id,first_name,last_name) VALUES (?,'Legacy','User')", person);
        db.update("""
                INSERT INTO users(id,person_id,username,password_hash,role,created_at,updated_at)
                VALUES (?,?,?,?,'USER',now(),now())
                """, id, person, username, new BCryptPasswordEncoder().encode(PASSWORD));
    }

    @Test
    void keepsLegacyAccountsAndMessagesAndStartsAFreshPeriodOnRejoin() throws Exception {
        assertThat(db.queryForList("""
                SELECT version FROM flyway_schema_history
                WHERE success AND version IN ('15','16','17') ORDER BY installed_rank
                """, String.class)).containsExactly("15", "16", "17");

        var owner = new Browser();
        var returning = new Browser();
        assertThat(owner.post("/auth/login", Map.of("username", "legacy-owner", "password", PASSWORD), 200)
                .path("id").asText()).isEqualTo(OWNER.toString());
        assertThat(returning.post("/auth/login", Map.of("username", "legacy-returning", "password", PASSWORD), 200)
                .path("id").asText()).isEqualTo(RETURNING.toString());
        assertThat(db.queryForObject("SELECT person_link_request_state FROM users WHERE id=?", String.class, RETURNING))
                .isNull();

        var history = owner.get(MESSAGES, 200);
        assertThat(history.path("totalElements").asText()).isEqualTo("2");
        assertThat(history.path("items").get(0).path("id").asText()).isEqualTo(GAP_MESSAGE.toString());
        assertThat(history.path("items").get(1).path("id").asText()).isEqualTo(OLD_MESSAGE.toString());
        assertThat(history.path("items").get(1).path("authorId").asText()).isEqualTo(RETURNING.toString());
        returning.get(MESSAGES, 404);

        owner.post("/conversations/" + CONVERSATION + "/participants", Map.of("userId", RETURNING), 201);
        var visible = returning.get(MESSAGES, 200);
        assertThat(visible.path("totalElements").asText()).isEqualTo("0");
        assertThat(visible.path("items").size()).isZero();

        var sent = returning.post(MESSAGES, Map.of("body", "After rejoining"), 201);
        assertThat(returning.get(MESSAGES, 200).path("items").get(0).path("id").asText())
                .isEqualTo(sent.path("id").asText());
        var ownerHistory = owner.get(MESSAGES, 200);
        assertThat(ownerHistory.path("totalElements").asText()).isEqualTo("3");
        assertThat(ownerHistory.path("items").get(2).path("authorId").asText()).isEqualTo(RETURNING.toString());
        assertThat(db.queryForObject("""
                SELECT count(*) FROM conversation_participation_periods
                WHERE conversation_id=? AND user_id=? AND joined_at=? AND left_at=?
                """, Long.class, CONVERSATION, RETURNING, JOINED, LEFT)).isEqualTo(1L);
    }

    private final class Browser {
        private final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();

        JsonNode get(String path, int status) throws Exception {
            return send(request(path).GET(), status);
        }

        JsonNode post(String path, Object body, int status) throws Exception {
            var csrf = get("/auth/csrf", 200);
            return send(request(path).header(csrf.path("headerName").asText(), csrf.path("token").asText())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))), status);
        }

        private HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api" + path))
                    .timeout(Duration.ofSeconds(12));
        }

        private JsonNode send(HttpRequest.Builder request, int status) throws Exception {
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as("%s: %s", response.uri(), response.body()).isEqualTo(status);
            return json.readTree(response.body());
        }
    }
}
