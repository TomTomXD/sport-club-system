package cz.jpmad.springprojecttemplate;

import cz.jpmad.springprojecttemplate.api.event.EventDtos;
import cz.jpmad.springprojecttemplate.service.event.EventService;
import cz.jpmad.springprojecttemplate.service.team.TeamDomainService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.servlet.session.cookie.secure=false")
@Testcontainers
class EventsTests {
    @Container static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @TestConfiguration
    static class TestTime {
        @Bean
        @Primary
        TestClock eventClock() {
            return new TestClock();
        }
    }

    static final class TestClock extends Clock {
        private volatile Instant current;

        void at(String value) {
            current = Instant.parse(value);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return current == null ? Instant.parse("2026-10-26T10:00:00Z") : current;
        }
    }

    @LocalServerPort int port;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TestClock clock;
    @Autowired PasswordEncoder encoder;
    @Autowired EventService events;
    @Autowired TeamDomainService teams;
    @Autowired PlatformTransactionManager transactions;
    private static final String PASSWORD = "event-test-password";
    private static final String REASON = "Testovací ověření";
    private UUID season;
    private UUID football;
    private UUID basketball;
    private Browser admin;

    @BeforeEach
    void setup() throws Exception {
        clock.at("2026-10-26T10:00:00Z");
        jdbc.execute("TRUNCATE users,persons,club,audit_log,sports,seasons CASCADE");
        jdbc.update("INSERT INTO club(id,name) VALUES (1,'Test club')");
        admin = account(person("Správce"), "ADMIN", "STANDARD");
        season =
                id(
                        "INSERT INTO seasons(id,name,starts_on,ends_on) VALUES (?,'Test',DATE"
                            + " '2026-09-01',DATE '2027-07-01')");
        football = id("INSERT INTO sports(id,code,name) VALUES (?,'FOOTBALL','Fotbal')");
        basketball = id("INSERT INTO sports(id,code,name) VALUES (?,'BASKETBALL','Basketbal')");
    }

    @Test
    void publishingAndEditingUseSnapshotsScopesVersionsAndOneDeliveryPerRecipient()
            throws Exception {
        UUID club = team(football, "Fotbalový klub", true);
        UUID otherTeam = team(basketball, "Basketbalový klub", true);
        Browser coach = coach(club);
        Browser outsider = coach(otherTeam);
        Browser parent = account(person("Rodič"), "USER", "STANDARD");
        UUID childPerson = person("Dítě");
        UUID childPlayer = player(childPerson, club);
        UUID otherPlayer = player(person("Další hráč"), club);
        grant(parent, childPlayer);
        Browser child = account(childPerson, "USER", "CHILD");
        String event = create(coach, "TRAINING", List.of(club), null);
        parent.get(event, 404);
        child.get(event, 404);
        outsider.get(event, 404);
        assertThat(parent.get("/events", 200).path("totalElements").asText()).isEqualTo("0");
        assertThat(coach.get("/events/options", 200).path("teams").size()).isEqualTo(1);
        coach.post(event + "/publish", version("0"), 200);
        coach.post(event + "/publish", version("0"), 409);
        assertThat(coach.get(event, 200).path("participants").size()).isEqualTo(2);
        var own = child.get(event, 200).path("participants");
        assertThat(own.size()).isEqualTo(1);
        assertThat(own.get(0).path("playerId").asText()).isEqualTo(childPlayer.toString());
        assertThat(
                        parent.get(
                                        "/events?from=2026-10-27T00:00:00Z&to=2026-10-28T00:00:00Z"
                                            + "&type=TRAINING&teamSeasonId="
                                                + club,
                                        200)
                                .path("items")
                                .size())
                .isEqualTo(1);
        assertThat(parent.get("/events?teamSeasonId=" + otherTeam, 200).path("items").size())
                .isZero();

        String participant = event + "/participants/" + childPlayer;
        parent.put(
                event + "/participants/" + otherPlayer + "/availability",
                Map.of("version", "0", "availability", "AVAILABLE"),
                404);
        child.put(
                participant + "/availability",
                Map.of(
                        "version",
                        "0",
                        "availability",
                        "AVAILABLE",
                        "availabilityComment",
                        "Přijdu"),
                200);
        parent.put(
                participant + "/availability",
                Map.of("version", "0", "availability", "UNAVAILABLE"),
                409);
        coach.put(
                participant + "/availability",
                Map.of("version", "1", "availability", "UNKNOWN"),
                403);
        child.put(
                participant + "/attendance", Map.of("version", "1", "attendance", "PRESENT"), 403);
        coach.put(participant + "/attendance", Map.of("version", "1", "attendance", "LATE"), 409);
        coach.put(event + "/nomination", nomination("1", childPlayer, "1", "SELECTED"), 200);
        assertThat(parent.get(event, 200).path("participants").get(0).path("nomination").isNull())
                .isTrue();
        coach.post(event + "/nomination/publish", version("2"), 200);
        assertThat(parent.get(event, 200).path("participants").get(0).path("nomination").asText())
                .isEqualTo("SELECTED");
        coach.put(event + "/nomination", nomination("3", childPlayer, "3", "RESERVE"), 200);
        assertThat(child.get(event, 200).path("participants").get(0).path("nomination").asText())
                .isEqualTo("SELECTED");
        coach.post(event + "/nomination/publish", version("4"), 200);
        assertThat(parent.get(event, 200).path("participants").get(0).path("nomination").asText())
                .isEqualTo("RESERVE");
        assertThat(parent.get("/notifications/unread-count", 200).path("count").asInt())
                .isEqualTo(3);
        String notice = parent.get("/notifications", 200).path("items").get(0).path("id").asText();
        outsider.get("/notifications/" + notice, 404);
        child.get("/notifications/" + notice, 200);
        parent.post("/notifications/" + notice + "/read", Map.of(), 204);
        String readAt = parent.get("/notifications/" + notice, 200).path("readAt").asText();
        assertThat(readAt).isNotBlank();
        assertThat(child.get("/notifications/" + notice, 200).path("readAt").isNull()).isTrue();
        clock.at("2026-10-26T19:00:00Z");
        parent.post("/notifications/" + notice + "/read", Map.of(), 204);
        assertThat(parent.get("/notifications/" + notice, 200).path("readAt").asText())
                .isEqualTo(readAt);
        assertThat(parent.get("/notifications/unread-count", 200).path("count").asInt())
                .isEqualTo(2);
        parent.put(
                participant + "/availability",
                Map.of("version", "5", "availability", "UNKNOWN"),
                409);
        coach.patch(
                event, Map.of("version", "5", "schedule", schedule("Aktualizovaný trénink")), 200);
        assertThat(parent.get("/notifications/unread-count", 200).path("count").asInt())
                .isEqualTo(3);

        admin.post(
                "/players/" + childPlayer + "/guardians/" + parent.person + "/revoke",
                Map.of("reason", REASON),
                200);
        parent.get(event, 404);
        child.get(event, 401);
        assertThat(parent.get("/notifications/unread-count", 200).path("count").asInt()).isZero();
    }

    @Test
    void scheduleUsesPragueSeasonBoundariesAndRejectsAnInvalidDeadline() throws Exception {
        UUID home = team(football, "Domácí", true);
        var training = body("TRAINING", List.of(home), null);
        training.put("schedule", Map.of(
                "title", "Trénink",
                "startsAt", "2026-09-01T00:00:00+02:00",
                "endsAt", "2026-09-01T01:00:00+02:00"));
        var first = admin.post("/events", training, 201);
        assertThat(OffsetDateTime.parse(first.path("event").path("schedule").path("startsAt").asText())
                        .toInstant()).isEqualTo(Instant.parse("2026-08-31T22:00:00Z"));
        training.put("schedule", Map.of(
                "title", "Před sezónou",
                "startsAt", "2026-08-31T21:59:59Z",
                "endsAt", "2026-08-31T22:30:00Z"));
        assertField(admin.post("/events", training, 400), "schedule.startsAt");
        training.put("schedule", Map.of(
                "title", "Přes konec sezóny",
                "startsAt", "2027-06-30T21:00:00Z",
                "endsAt", "2027-06-30T22:00:01Z"));
        assertField(admin.post("/events", training, 400), "schedule.startsAt");
        training.put("schedule", Map.of(
                "title", "Konec sezóny",
                "startsAt", "2027-06-30T21:00:00Z",
                "endsAt", "2027-06-30T22:00:00Z"));
        admin.post("/events", training, 201);
        training.put("schedule", Map.of(
                "title", "Nulová délka",
                "startsAt", "2026-10-27T15:00:00Z",
                "endsAt", "2026-10-27T15:00:00Z"));
        assertField(admin.post("/events", training, 400), "schedule.endsAt");
        training.put("schedule", Map.of(
                "title", "Pozdní uzávěrka",
                "startsAt", "2026-10-27T15:00:00Z",
                "endsAt", "2026-10-27T16:00:00Z",
                "availabilityDeadline", "2026-10-27T15:00:01Z"));
        assertField(admin.post("/events", training, 400), "schedule.availabilityDeadline");
        assertThat(admin.get("/events", 200).path("totalElements").asText()).isEqualTo("2");
    }

    @Test
    void eventTeamsMustMatchTheSelectedSeasonAndExactClubSides() throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID otherClub = team(football, "Hostující klubový tým", true);
        UUID away = team(football, "Externí tým", false);
        UUID format = format(football);
        Map<String, Object> match = Map.of(
                "matchFormatId", format, "homeTeamSeasonId", home, "awayTeamSeasonId", away);
        assertField(admin.post("/events", body("TRAINING", List.of(home, home), null), 400),
                "teamSeasonIds");
        assertField(admin.post("/events", body("TRAINING", List.of(away), null), 400), "teamSeasonIds");
        assertField(admin.post("/events", body("TRAINING", List.of(), null), 400), "teamSeasonIds");
        assertField(admin.post("/events", body("TRAINING", List.of(home), match), 400), "match");
        assertField(admin.post("/events", body("MATCH", List.of(home), null), 400), "match");
        assertField(admin.post("/events", body("MATCH", List.of(home, otherClub), match), 400),
                "teamSeasonIds");
        var sameSide = new HashMap<>(match);
        sameSide.put("awayTeamSeasonId", home);
        assertField(admin.post("/events", body("MATCH", List.of(home), sameSide), 400),
                "match.awayTeamSeasonId");

        UUID previous = id("INSERT INTO seasons(id,name,starts_on,ends_on)"
                + " VALUES (?,'Předchozí',DATE '2025-09-01',DATE '2026-07-01')");
        var wrongSeason = body("TRAINING", List.of(home), null);
        wrongSeason.put("seasonId", previous);
        wrongSeason.put("schedule", Map.of(
                "title", "Jiná sezóna",
                "startsAt", "2025-10-27T15:00:00Z",
                "endsAt", "2025-10-27T16:00:00Z"));
        assertField(admin.post("/events", wrongSeason, 400), "teamSeasonIds");

        var coach = coach(home);
        coach.post("/events", body("TRAINING", List.of(), null), 403);
        coach.post("/events", body("TRAINING", List.of(home, otherClub), null), 403);
        assertThat(admin.get("/events", 200).path("totalElements").asText()).isEqualTo("0");
        Map<String, Object> visitorMatch = Map.of(
                "matchFormatId", format, "homeTeamSeasonId", away, "awayTeamSeasonId", home);
        String visiting = create(coach, "MATCH", List.of(home), visitorMatch);
        assertThat(coach.get(visiting, 200).path("match").path("awayTeamSeasonId").asText())
                .isEqualTo(home.toString());
    }

    @Test
    void derivesCompetitionMatchFieldsAndValidatesLegacySelections() throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID away = team(football, "Hosté", false);
        UUID unregistered = team(football, "Nepřihlášený tým", false);
        UUID format = format(football);
        UUID competition = id("INSERT INTO competitions(id,sport_id,name) VALUES (?,?,'Liga')", football);
        UUID round = id(
                "INSERT INTO competition_seasons(id,competition_id,season_id,match_format_id) VALUES (?,?,?,?)",
                competition, season, format);
        jdbc.update(
                "INSERT INTO competition_entries(competition_season_id,team_season_id) VALUES (?,?),(?,?)",
                round, home, round, away);
        Browser coach = coach(home);
        var sides = Map.<String, Object>of(
                "competitionSeasonId", round, "homeTeamSeasonId", home, "awayTeamSeasonId", away);
        var request = body("MATCH", List.of(), sides);
        request.remove("teamSeasonIds");

        var created = coach.post("/events", request, 201);
        String path = "/events/" + created.path("event").path("id").asText();
        var persisted = coach.get(path, 200);
        assertThat(persisted.path("teams").size()).isEqualTo(1);
        assertThat(persisted.path("teams").get(0).path("id").asText()).isEqualTo(home.toString());
        assertThat(persisted.path("match").path("matchFormatId").asText()).isEqualTo(format.toString());
        coach.post("/events", body("MATCH", List.of(home), match(round, format, home, away)), 201);

        assertField(coach.post("/events", body("MATCH", List.of(home, home), sides), 400), "teamSeasonIds");
        UUID otherFormat = id(
                "INSERT INTO match_formats(id,sport_id,name,score_mode,allow_draw,period_label)"
                    + " VALUES (?,?,'Alternativa','SUM_SCORE',TRUE,'Poločas')",
                football);
        assertField(coach.post("/events", body("MATCH", List.of(home), match(round, otherFormat, home, away)), 400),
                "match.competitionSeasonId");
        var invalidSides = new HashMap<>(sides);
        invalidSides.put("awayTeamSeasonId", unregistered);
        request.put("match", invalidSides);
        assertField(coach.post("/events", request, 400), "match.competitionSeasonId");
        assertThat(admin.get("/events", 200).path("totalElements").asText()).isEqualTo("2");
    }

    @Test
    void derivedMatchTeamsDoNotRelaxCoachOrFriendlyMatchRequirements() throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID otherClub = team(football, "Další klubový tým", true);
        UUID external = team(football, "Externí tým", false);
        UUID otherExternal = team(football, "Druhý externí tým", false);
        UUID format = format(football);
        Browser coach = coach(home);
        var match = new HashMap<String, Object>(Map.of("homeTeamSeasonId", home, "awayTeamSeasonId", external));
        var request = body("MATCH", List.of(), match);
        request.remove("teamSeasonIds");

        assertField(coach.post("/events", request, 400), "match.matchFormatId");
        match.put("matchFormatId", format);
        coach.post("/events", request, 201);
        match.put("awayTeamSeasonId", otherClub);
        coach.post("/events", request, 403);
        var clubMatch = admin.post("/events", request, 201);
        assertThat(clubMatch.path("teams").size()).isEqualTo(2);

        match.put("homeTeamSeasonId", otherExternal);
        match.put("awayTeamSeasonId", external);
        coach.post("/events", request, 403);
        assertThat(admin.post("/events", request, 201).path("teams").isEmpty()).isTrue();

        var training = body("TRAINING", List.of(home), null);
        training.remove("teamSeasonIds");
        assertField(admin.post("/events", training, 400), "teamSeasonIds");
    }

    @Test
    void availabilityAtTheDefaultDeadlineAndCorrectionsAfterCompletionKeepAttendanceSeparate()
            throws Exception {
        UUID home = team(football, "Tým", true);
        var coach = coach(home);
        var member = account(person("Sportovec"), "USER", "STANDARD");
        UUID player = player(member.person, home);
        var request = body("TRAINING", List.of(home), null);
        var withoutDeadline = new HashMap<>(schedule("Bez uzávěrky"));
        withoutDeadline.remove("availabilityDeadline");
        request.put("schedule", withoutDeadline);
        String event = "/events/" + coach.post("/events", request, 201).path("event").path("id").asText();
        coach.post(event + "/publish", version("0"), 200);
        coach.post(event + "/publish", version("1"), 409);
        coach.post(event + "/complete", version("1"), 409);
        clock.at("2026-10-27T15:00:00Z");
        String participant = event + "/participants/" + player;
        var atStart = member.put(participant + "/availability",
                Map.of("version", "0", "availability", "AVAILABLE"), 200);
        assertThat(atStart.path("availability").asText()).isEqualTo("AVAILABLE");
        coach.get(event + "/eligible-participants?teamSeasonId=" + home, 409);
        coach.post(event + "/cancel", version("1"), 409);
        assertField(coach.put(participant + "/attendance",
                Map.of("version", "1", "attendance", "PRESENT", "played", true), 400), "played");
        coach.put(participant + "/attendance", Map.of("version", "1", "attendance", "PRESENT"), 200);

        clock.at("2026-10-27T16:00:00Z");
        var completed = coach.post(event + "/complete", version("1"), 200);
        assertThat(completed.path("event").path("status").asText()).isEqualTo("COMPLETED");
        var correction = Map.of("version", "2", "attendance", "LATE");
        coach.put(participant + "/attendance", correction, 403);
        assertField(admin.put(participant + "/attendance", correction, 400), "reason");
        admin.put(participant + "/attendance",
                Map.of("version", "2", "attendance", "LATE", "reason", REASON), 200);
        var corrected = admin.put(participant + "/availability", Map.of(
                "version", "3", "availability", "UNAVAILABLE", "reason", REASON), 200);
        assertThat(corrected.path("availability").asText()).isEqualTo("UNAVAILABLE");
        assertThat(corrected.path("attendance").asText()).isEqualTo("LATE");
        assertThat(jdbc.queryForList(
                        "SELECT action FROM audit_log WHERE entity_key->>'id'=? AND action LIKE '%_CORRECTED'",
                        String.class,
                        event.substring("/events/".length())))
                .containsExactlyInAnyOrder("EVENT_ATTENDANCE_CORRECTED", "EVENT_AVAILABILITY_CORRECTED");
    }

    @Test
    void matchEnforcesSportAndCompetitionThenRecordsAttendanceSeparately() throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID away = team(football, "Hosté", false);
        UUID wrong = team(basketball, "Jiný sport", false);
        UUID format = format(football);
        UUID competition =
                id("INSERT INTO competitions(id,sport_id,name) VALUES (?,?,'Liga')", football);
        UUID round =
                id(
                        "INSERT INTO"
                            + " competition_seasons(id,competition_id,season_id,match_format_id)"
                            + " VALUES (?,?,?,?)",
                        competition,
                        season,
                        format);
        jdbc.update(
                "INSERT INTO competition_entries(competition_season_id,team_season_id) VALUES"
                    + " (?,?),(?,?)",
                round,
                home,
                round,
                away);
        UUID idle = team(football, "Volný tým", false);
        UUID idleTwo = team(football, "Druhý volný tým", false);
        jdbc.update(
                "INSERT INTO competition_entries(competition_season_id,team_season_id) VALUES"
                    + " (?,?),(?,?)",
                round,
                idle,
                round,
                idleTwo);
        jdbc.update(
                "INSERT INTO"
                    + " competition_ranking_criteria(competition_season_id,priority,metric,direction)"
                    + " VALUES (?,1,'POINTS','DESC'),(?,2,'SCORE_DIFFERENCE','DESC')",
                round,
                round);
        id(
                "INSERT INTO"
                    + " competition_point_rules(id,competition_season_id,outcome,ending,points)"
                    + " VALUES (?,?,'WIN','REGULATION',3)",
                round);
        id(
                "INSERT INTO"
                    + " competition_point_rules(id,competition_season_id,outcome,ending,points)"
                    + " VALUES (?,?,'LOSS','REGULATION',0)",
                round);
        Browser coach = coach(home);
        Browser parent = account(person("Rodič"), "USER", "STANDARD");
        UUID childPerson = person("Hráč");
        UUID player = player(childPerson, home);
        grant(parent, player);
        Browser child = account(childPerson, "USER", "CHILD");
        Browser outsider = coach(team(football, "Cizí tým", true));
        assertThat(
                        coach.get("/events/options", 200)
                                .path("competitions")
                                .get(0)
                                .path("teamSeasonIds")
                                .size())
                .isEqualTo(4);
        coach.post("/events", body("MATCH", List.of(home), match(round, format, home, wrong)), 400);
        String event = create(coach, "MATCH", List.of(home), match(round, format, home, away));
        String pendingEvent = create(coach, "MATCH", List.of(home), match(round, format, home, away));
        String table = "/competition-seasons/" + round + "/standings";
        String decisions = table + "/tie-decisions";
        String roundMatches = "/competition-seasons/" + round + "/matches";
        child.get("/competition-seasons/" + round, 403);
        outsider.get(table, 404);
        outsider.get(roundMatches, 404);
        assertThat(
                        child.get("/team-seasons/" + home + "/competitions", 200)
                                .path("totalElements")
                                .asText())
                .isEqualTo("1");
        String result = resultPath(event);
        coach.post(event + "/publish", version("0"), 200);
        assertThat(child.get(roundMatches, 200).path("totalElements").asText()).isEqualTo("1");
        assertThat(admin.get(roundMatches, 200).path("totalElements").asText()).isEqualTo("2");
        coach.put(result + "/draft", draft("0", null, null, 2, 1), 409);
        String row = event + "/participants/" + player;
        clock.at("2026-10-27T17:00:00Z");
        outsider.get(result, 404);
        child.put(result + "/draft", draft("0", null, null, 2, 1), 403);
        parent.put(result + "/draft", draft("0", null, null, 2, 1), 403);
        coach.post(event + "/complete", version("1"), 409);
        coach.put(
                result + "/draft", draft("0", null, null, 1, 1), 400); // ročník nemá pravidlo DRAW
        var staged = coach.put(result + "/draft", draft("0", null, null, 2, 1), 200);
        String revision = staged.path("draft").path("id").asText();
        assertThat(child.get(result, 200).path("draft").isNull()).isTrue();
        assertThat(child.get(result, 200).path("history").path("totalElements").asText())
                .isEqualTo("0");
        coach.put(result + "/draft", draft("0", null, null, 3, 1), 409);
        assertThat(
                        coach.post(result + "/" + revision + "/confirm", matchVersion("1"), 409)
                                .path("code")
                                .asText())
                .isEqualTo("RESULT_ATTENDANCE_INCOMPLETE");
        assertThat(coach.get(event, 200).path("event").path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(child.get(result, 200).path("active").isNull()).isTrue();
        assertThat(child.get(table, 200).path("resultsRevision").asText()).isEqualTo("0");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT locked_at IS NOT NULL FROM match_formats WHERE id=?",
                                Boolean.class,
                                format))
                .isFalse();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT locked_at IS NOT NULL FROM competition_seasons WHERE id=?",
                                Boolean.class,
                                round))
                .isFalse();
        jdbc.update("UPDATE competition_point_rules SET points=4 WHERE competition_season_id=? AND outcome='WIN'", round);
        assertThat(coach.post(result + "/" + revision + "/confirm", matchVersion("1"), 409)
                        .path("code").asText()).isEqualTo("RESULT_RULES_CHANGED");
        jdbc.update("UPDATE competition_point_rules SET points=3 WHERE competition_season_id=? AND outcome='WIN'", round);
        coach.put(
                row + "/attendance",
                Map.of("version", "0", "attendance", "ABSENT", "played", true),
                400);
        var saved =
                coach.put(
                        row + "/attendance",
                        Map.of("version", "0", "attendance", "LATE", "played", true),
                        200);
        assertThat(saved.path("played").asBoolean()).isTrue();
        assertThat(saved.path("availability").isNull()).isTrue();
        assertThat(saved.path("nomination").isNull()).isTrue();
        String confirmation = result + "/" + revision + "/confirm";
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> coach.send("POST", confirmation, matchVersion("1"), 200, 409));
            var second = pool.submit(() -> coach.send("POST", confirmation, matchVersion("1"), 200, 409));
            assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .extracting(response -> response.path("code").asText())
                    .containsExactlyInAnyOrder("", "OPTIMISTIC_LOCK_CONFLICT");
        } finally {
            pool.shutdownNow();
        }
        assertThat(child.get(result, 200).path("active").path("score").path("homeScore").asInt())
                .isEqualTo(2);
        var closed = coach.get(event, 200).path("event");
        assertThat(closed.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(closed.path("version").asText()).isEqualTo("2");
        var standings = child.get(table, 200);
        assertThat(standings.path("resultsRevision").asText()).isEqualTo("1");
        var rows = standings.path("rows");
        assertThat(rows.get(0).path("teamSeasonId").asText()).isEqualTo(home.toString());
        assertThat(rows.get(0).path("points").asText()).isEqualTo("3");
        assertThat(rows.get(1).path("rank").asInt()).isEqualTo(2);
        assertThat(rows.get(2).path("rank").asInt()).isEqualTo(2);
        child.post(event + "/complete", version("1"), 403);
        assertThat(coach.post(event + "/complete", version("1"), 200).path("event"))
                .isEqualTo(closed);
        assertThat(child.get(table, 200).path("resultsRevision").asText()).isEqualTo("1");
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM audit_log WHERE action='EVENT_COMPLETED' AND entity_key->>'id'=?",
                        Long.class, event.substring("/events/".length())))
                .isEqualTo(1);
        var decide =
                Map.of(
                        "resultsRevision",
                        "1",
                        "reason",
                        REASON,
                        "teamSeasonIds",
                        List.of(idleTwo, idle));
        child.post(decisions, decide, 403);
        admin.post(
                decisions,
                Map.of(
                        "resultsRevision",
                        "1",
                        "reason",
                        REASON,
                        "teamSeasonIds",
                        List.of(away, idle)),
                409);
        var decided = admin.post(decisions, decide, 200);
        assertThat(decided.path("rows").get(1).path("teamSeasonId").asText())
                .isEqualTo(idleTwo.toString());
        var decisionId = decided.path("ties").get(0).path("decisionId").asText();
        admin.post(decisions, decide, 409);
        admin.post(
                decisions,
                Map.of(
                        "resultsRevision",
                        "1",
                        "reason",
                        REASON,
                        "supersedesDecisionId",
                        decisionId,
                        "teamSeasonIds",
                        List.of(idle, idleTwo)),
                200);
        assertThat(admin.get(decisions, 200).path("totalElements").asText()).isEqualTo("2");
        coach.put(
                row + "/attendance",
                Map.of("version", "1", "attendance", "PRESENT", "played", true),
                403);
        admin.put(
                row + "/attendance",
                Map.of("version", "1", "attendance", "PRESENT", "played", true, "reason", REASON),
                200);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT attendance FROM match_result_players WHERE"
                                    + " result_revision_id=?",
                                String.class,
                                UUID.fromString(revision)))
                .isEqualTo("LATE");
        assertThat(admin.get(event, 200).path("match").path("awayTeamName").asText())
                .isEqualTo("Hosté");
        assertThat(jdbc.queryForObject("SELECT locked_at IS NOT NULL FROM match_formats WHERE id=?",
                        Boolean.class, format)).isTrue();
        assertThat(jdbc.queryForObject("SELECT locked_at IS NOT NULL FROM competition_seasons WHERE id=?",
                        Boolean.class, round)).isTrue();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM audit_log WHERE"
                                    + " action='EVENT_ATTENDANCE_CORRECTED'",
                                Long.class))
                .isEqualTo(1);

        assertThat(
                        coach.put(result + "/draft", draft("2", null, REASON, 3, 1), 409)
                                .path("code")
                                .asText())
                .isEqualTo("RESULT_BASE_CONFLICT");
        coach.put(result + "/draft", draft("2", revision, null, 3, 1), 400);
        var correction =
                coach.put(result + "/draft", draft("2", revision, REASON, 3, 1), 200)
                        .path("draft")
                        .path("id")
                        .asText();
        coach.send("DELETE", pendingEvent, version("0"), 204);
        admin.post("/seasons/" + season + "/archive", Map.of(), 200);
        coach.post(result + "/" + correction + "/confirm", matchVersion("3"), 403);
        admin.post(result + "/" + correction + "/confirm", matchVersion("3"), 200);
        assertThat(child.get(result, 200).path("active").path("correctionReason").isNull())
                .isTrue();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT attendance FROM match_result_players WHERE"
                                    + " result_revision_id=?",
                                String.class,
                                UUID.fromString(correction)))
                .isEqualTo("PRESENT");
        assertThatThrownBy(
                        () ->
                                jdbc.update(
                                        "UPDATE match_result_revisions SET home_score=0 WHERE id=?",
                                        UUID.fromString(revision)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(
                        () ->
                                jdbc.update(
                                        "UPDATE match_result_players SET played=false WHERE"
                                            + " result_revision_id=?",
                                        UUID.fromString(revision)))
                .isInstanceOf(DataIntegrityViolationException.class);
        var annulled =
                admin.post(
                        result + "/annul",
                        Map.of(
                                "matchVersion",
                                "4",
                                "supersedesRevisionId",
                                correction,
                                "correctionReason",
                                REASON),
                        200);
        assertThat(annulled.path("active").isNull()).isTrue();
        assertThat(annulled.path("history").path("items").get(0).path("status").asText())
                .isEqualTo("ANNULLED");
        assertThat(
                        annulled.path("history")
                                .path("items")
                                .get(2)
                                .path("score")
                                .path("homeScore")
                                .asInt())
                .isEqualTo(2);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT results_revision FROM competition_seasons WHERE id=?",
                                Long.class,
                                round))
                .isEqualTo(3);
        assertThat(child.get(table, 200).path("ties").get(0).path("decisionId").isNull()).isTrue();
        assertThat(admin.post(decisions, decide, 409).path("code").asText())
                .isEqualTo("OPTIMISTIC_LOCK_CONFLICT");
        assertThat(admin.get(event, 200).path("event").path("status").asText())
                .isEqualTo("COMPLETED");
    }

    @Test
    void legacyPublishedResultRequiresMatchingAttendanceBeforeCompletion() throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID away = team(football, "Hosté", false);
        UUID player = player(person("Hráč"), home);
        Browser coach = coach(home);
        String event = create(coach, "MATCH", List.of(home), Map.of(
                "matchFormatId", format(football), "homeTeamSeasonId", home, "awayTeamSeasonId", away));
        coach.post(event + "/publish", version("0"), 200);
        clock.at("2026-10-27T17:00:00Z");
        String attendance = event + "/participants/" + player + "/attendance";
        coach.put(attendance, Map.of("version", "0", "attendance", "PRESENT", "played", true), 200);
        String result = resultPath(event);
        String revision = coach.put(result + "/draft", draft("0", null, null, 2, 1), 200)
                .path("draft").path("id").asText();
        coach.post(result + "/" + revision + "/confirm", matchVersion("1"), 200);

        // Simulate a result confirmed by an older backend, before confirmation also completed the event.
        jdbc.update("UPDATE events SET status='PUBLISHED',version=1 WHERE id=?",
                UUID.fromString(event.substring("/events/".length())));
        coach.put(attendance, Map.of("version", "1", "attendance", "LATE", "played", true), 200);
        assertThat(coach.post(event + "/complete", version("1"), 409).path("code").asText())
                .isEqualTo("RESULT_ATTENDANCE_CHANGED");
        assertThat(coach.get(event, 200).path("event").path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(coach.get(result, 200).path("active").path("id").asText()).isEqualTo(revision);

        coach.put(attendance, Map.of("version", "2", "attendance", "PRESENT", "played", true), 200);
        assertThat(coach.post(event + "/complete", version("1"), 200)
                        .path("event").path("status").asText())
                .isEqualTo("COMPLETED");
    }

    @Test
    void explicitWithdrawalAllowsMembershipEndAndCancelledEventPreservesParticipation()
            throws Exception {
        UUID team = team(football, "Tým", true);
        Browser coach = coach(team);
        Browser parent = account(person("Rodič"), "USER", "STANDARD");
        UUID player = player(person("Hráč"), team);
        grant(parent, player);
        String event = create(coach, "OTHER", List.of(team), null);
        coach.post(event + "/publish", version("0"), 200);
        UUID membership =
                jdbc.queryForObject(
                        "SELECT id FROM player_team_memberships WHERE player_id=?",
                        UUID.class,
                        player);
        var interval = Map.of("validFrom", "2026-09-01", "validTo", "2026-10-27");
        admin.patch("/player-memberships/" + membership, interval, 409);
        coach.post(
                event + "/participants/" + player + "/withdraw",
                Map.of("version", "0", "reason", REASON),
                200);
        admin.patch("/player-memberships/" + membership, interval, 200);
        assertThat(parent.get(event, 200).path("participants").get(0).path("withdrawn").asBoolean())
                .isTrue();
        admin.post(
                event + "/participants/" + player + "/restore",
                Map.of("version", "1", "reason", REASON),
                409);
        coach.post(event + "/cancel", version("2"), 200);
        assertThat(parent.get(event, 200).path("event").path("status").asText())
                .isEqualTo("CANCELLED");
        assertThat(parent.get("/notifications/unread-count", 200).path("count").asInt())
                .isEqualTo(2);
    }

    @Test
    void closesUnplayedMatchBeforeArchivingAndPreservesEventsWithRecordedPlay() throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID away = team(football, "Hosté", false);
        UUID player = player(person("Hráč"), home);
        Browser parent = account(person("Rodič"), "USER", "STANDARD");
        grant(parent, player);
        Browser coach = coach(home);
        String match = create(coach, "MATCH", List.of(home), Map.of(
                "matchFormatId", format(football), "homeTeamSeasonId", home, "awayTeamSeasonId", away));
        String practice = create(coach, "TRAINING", List.of(home), null);
        String draftEvent = create(coach, "OTHER", List.of(home), null);
        coach.post(match + "/publish", version("0"), 200);
        coach.post(practice + "/publish", version("0"), 200);

        String seasonPath = "/seasons/" + season;
        coach.get(seasonPath + "/archive-blockers", 403);
        assertThat(admin.get(seasonPath + "/archive-blockers?size=1", 200)
                        .path("totalElements").asText()).isEqualTo("3");
        var blockers = admin.get(seasonPath + "/archive-blockers", 200).path("items");
        var states = new HashMap<String, String>();
        blockers.forEach(item -> states.put(item.path("id").asText(), item.path("status").asText()));
        assertThat(states).containsExactlyInAnyOrderEntriesOf(Map.of(
                match.substring(8), "PUBLISHED", practice.substring(8), "PUBLISHED",
                draftEvent.substring(8), "DRAFT"));
        assertThat(admin.post(seasonPath + "/archive", Map.of(), 409).path("code").asText())
                .isEqualTo("SEASON_HAS_OPEN_EVENTS");

        clock.at("2026-10-27T17:00:00Z");
        assertThat(coach.post(match + "/cancel", version("1"), 409).path("code").asText())
                .isEqualTo("EVENT_CANCELLATION_REASON_REQUIRED");
        String result = resultPath(match);
        String revision = coach.put(result + "/draft", draft("0", null, null, 2, 1), 200)
                .path("draft").path("id").asText();
        var cancellation = Map.of("version", "1", "reason", REASON);
        assertThat(coach.post(match + "/cancel", cancellation, 409).path("code").asText())
                .isEqualTo("EVENT_HAS_RECORDED_PROGRESS");
        coach.send("DELETE", result + "/" + revision, matchVersion("1"), 200);

        coach.put(practice + "/participants/" + player + "/attendance",
                Map.of("version", "0", "attendance", "PRESENT"), 200);
        assertThat(coach.post(practice + "/cancel", cancellation, 409).path("code").asText())
                .isEqualTo("EVENT_HAS_RECORDED_PROGRESS");
        parent.post(match + "/cancel", cancellation, 403);
        assertThat(coach.post(match + "/cancel", cancellation, 200)
                        .path("event").path("status").asText()).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT reason FROM audit_log WHERE action='EVENT_CANCELLED'",
                        String.class)).isEqualTo(REASON);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM match_result_revisions", Long.class)).isZero();
        assertThat(parent.get("/notifications/unread-count", 200).path("count").asInt()).isEqualTo(3);

        coach.post(practice + "/complete", version("1"), 200);
        coach.send("DELETE", draftEvent, version("0"), 204);
        assertThat(admin.get(seasonPath + "/archive-blockers", 200)
                        .path("totalElements").asText()).isEqualTo("0");
        assertThat(admin.post(seasonPath + "/archive", Map.of(), 200).path("archived").asBoolean()).isTrue();
    }

    @Test
    void onlyCurrentDraftCanBeDeletedEvenWhenItAlreadyHasMatchConfiguration() throws Exception {
        UUID home = team(football, "Klubový tým", true);
        UUID away = team(football, "Externí tým", false);
        var match =
                Map.<String, Object>of(
                        "matchFormatId", format(football),
                        "homeTeamSeasonId", home,
                        "awayTeamSeasonId", away);
        var coach = coach(home);
        String draft = create(coach, "MATCH", List.of(home), match);
        coach.patch(draft, Map.of("version", "0", "schedule", schedule("Upravený koncept")), 200);
        assertThat(coach.send("DELETE", draft, version("0"), 409).path("code").asText())
                .isEqualTo("OPTIMISTIC_LOCK_CONFLICT");
        assertThat(coach.get(draft, 200).path("event").path("status").asText()).isEqualTo("DRAFT");
        coach.send("DELETE", draft, version("1"), 204);
        admin.get(draft, 404);
        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM audit_log WHERE action=? AND entity_key->>'id'=?",
                        Long.class,
                        "EVENT_DRAFT_DISCARDED",
                        draft.substring("/events/".length())))
                .isEqualTo(1);

        String published = create(coach, "MATCH", List.of(home), match);
        coach.post(published + "/publish", version("0"), 200);
        assertThat(coach.send("DELETE", published, version("1"), 409).path("code").asText())
                .isEqualTo("STATE_CONFLICT");
        var retained = coach.get(published, 200);
        assertThat(retained.path("event").path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(retained.path("match").path("awayTeamSeasonId").asText())
                .isEqualTo(away.toString());
    }

    @Test
    void coachCanAddLateMemberForEventDateWithoutDuplicatingParticipationOrDelivery()
            throws Exception {
        UUID home = team(football, "Klubový tým", true);
        var coach = coach(home);
        var existing = account(person("Původní účastník"), "USER", "STANDARD");
        UUID existingPlayer = player(existing.person, home);
        String event = create(coach, "TRAINING", List.of(home), null);
        coach.post(event + "/publish", version("0"), 200);
        String eligible = event + "/eligible-participants?teamSeasonId=" + home;
        existing.get(eligible, 403);

        var newcomer = account(person("Nový člen"), "USER", "STANDARD");
        UUID newPlayer =
                id("INSERT INTO player_profiles(id,person_id) VALUES (?,?)", newcomer.person);
        UUID tooLate = id("INSERT INTO player_profiles(id,person_id) VALUES (?,?)", person("Pozdě"));
        String memberships = "/team-seasons/" + home + "/player-memberships";
        admin.post(memberships, Map.of("playerId", newPlayer, "validFrom", "2026-10-27"), 201);
        admin.post(memberships, Map.of("playerId", tooLate, "validFrom", "2026-10-28"), 201);
        var candidates = coach.get(eligible, 200);
        assertThat(candidates.size()).isEqualTo(1);
        assertThat(candidates.get(0).path("id").asText()).isEqualTo(newPlayer.toString());

        String participants = event + "/participants";
        coach.post(
                participants, Map.of("version", "1", "teamSeasonId", home, "playerId", tooLate), 409);
        var added =
                coach.post(
                        participants,
                        Map.of("version", "1", "teamSeasonId", home, "playerId", newPlayer),
                        200);
        assertThat(added.path("event").path("version").asText()).isEqualTo("2");
        assertThat(added.path("participants").valueStream().map(p -> p.path("playerId").asText()))
                .containsExactlyInAnyOrder(existingPlayer.toString(), newPlayer.toString());
        var remaining = coach.get(eligible, 200);
        assertThat(remaining.isArray()).isTrue();
        assertThat(remaining.size()).isZero();

        coach.post(
                participants,
                Map.of("version", "2", "teamSeasonId", home, "playerId", newPlayer),
                409);
        assertThat(coach.get(event, 200).path("event").path("version").asText()).isEqualTo("2");
        assertThat(newcomer.get("/notifications", 200).path("totalElements").asText()).isEqualTo("1");
        assertThat(existing.get("/notifications", 200).path("totalElements").asText()).isEqualTo("1");
    }

    @Test
    void onlyAdminCanRestoreWithdrawnParticipantAndKeepTheirAvailability() throws Exception {
        UUID home = team(football, "Klubový tým", true);
        var coach = coach(home);
        var member = account(person("Sportovec"), "USER", "STANDARD");
        UUID player = player(member.person, home);
        String event = create(coach, "TRAINING", List.of(home), null);
        coach.post(event + "/publish", version("0"), 200);
        String participant = event + "/participants/" + player;
        member.put(
                participant + "/availability",
                Map.of("version", "0", "availability", "AVAILABLE"),
                200);
        coach.post(participant + "/withdraw", Map.of("version", "1", "reason", REASON), 200);

        var correction = Map.of("version", "2", "reason", REASON);
        coach.post(participant + "/restore", correction, 403);
        var restored = admin.post(participant + "/restore", correction, 200);
        var row = restored.path("participants").get(0);
        assertThat(row.path("playerId").asText()).isEqualTo(player.toString());
        assertThat(row.path("withdrawn").booleanValue()).isFalse();
        assertThat(row.path("availability").asText()).isEqualTo("AVAILABLE");
        assertThat(row.path("version").asText()).isEqualTo("3");
    }

    @Test
    void requiresSelectedAttendanceAndRecordsActualPlayOutsidePublishedNomination() throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID away = team(football, "Hosté", false);
        UUID selected = player(person("Nominovaný"), home);
        UUID reserve = player(person("Náhradník"), home);
        Browser unused = account(person("Nenominovaný"), "USER", "STANDARD");
        UUID unusedPlayer = player(unused.person, home);
        Browser coach = coach(home);
        String event = create(coach, "MATCH", List.of(home), Map.of(
                "matchFormatId", format(football), "homeTeamSeasonId", home, "awayTeamSeasonId", away));
        coach.post(event + "/publish", version("0"), 200);
        String participants = event + "/participants/";
        unused.put(participants + unusedPlayer + "/availability", Map.of("version", "0", "availability", "AVAILABLE"), 200);
        coach.put(event + "/nomination", Map.of("version", "1", "entries", List.of(
                Map.of("playerId", selected, "version", "0", "nomination", "SELECTED"),
                Map.of("playerId", reserve, "version", "0", "nomination", "RESERVE"))), 200);
        coach.post(event + "/nomination/publish", version("2"), 200);

        clock.at("2026-10-27T17:00:00Z");
        UUID replacement = player(person("Doplněný hráč"), home);
        assertThat(coach.get(event + "/eligible-participants?teamSeasonId=" + home, 200)
                        .get(0).path("id").asText()).isEqualTo(replacement.toString());
        coach.post(event + "/participants", Map.of("version", "3", "teamSeasonId", home, "playerId", replacement), 200);
        coach.put(participants + replacement + "/attendance", Map.of("version", "0", "attendance", "PRESENT", "played", true), 200);
        String result = resultPath(event);
        String revision = coach.put(result + "/draft", draft("0", null, null, 2, 1), 200)
                .path("draft").path("id").asText();
        String confirmation = result + "/" + revision + "/confirm";
        assertThat(coach.post(confirmation, matchVersion("1"), 409).path("code").asText())
                .isEqualTo("RESULT_ATTENDANCE_INCOMPLETE");
        coach.put(participants + selected + "/attendance", Map.of("version", "2", "attendance", "PRESENT", "played", true), 200);
        coach.put(participants + reserve + "/attendance", Map.of("version", "2", "attendance", "PRESENT"), 200);
        assertThat(coach.post(confirmation, matchVersion("1"), 409).path("code").asText())
                .isEqualTo("RESULT_ATTENDANCE_INCOMPLETE");
        coach.put(participants + reserve + "/attendance", Map.of("version", "3", "attendance", "PRESENT", "played", false), 200);
        coach.post(confirmation, matchVersion("1"), 200);
        assertThat(jdbc.queryForList("SELECT player_id FROM match_result_players WHERE result_revision_id=? AND played",
                        UUID.class, UUID.fromString(revision))).containsExactlyInAnyOrder(selected, replacement);
        assertThat(unused.get(event, 200).path("participants").get(0).path("availability").asText()).isEqualTo("AVAILABLE");
        coach.get(event + "/eligible-participants?teamSeasonId=" + home, 409);
    }

    @Test
    void requiresExplicitSideForDualMembersBeforePublishingMatch() throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID away = team(football, "Hostující klubový tým", true);
        UUID player = player(person("Hráč obou týmů"), home);
        id("INSERT INTO player_team_memberships(id,team_season_id,player_id,valid_from) VALUES (?,?,?,DATE '2026-09-01')",
                away, player);
        String event = create(admin, "MATCH", List.of(home, away), Map.of(
                "matchFormatId", format(football), "homeTeamSeasonId", home, "awayTeamSeasonId", away));
        String choices = event + "/participant-side-choices";
        var candidates = admin.get(choices, 200);
        assertThat(candidates.size()).isEqualTo(1);
        assertThat(candidates.get(0).path("playerId").asText()).isEqualTo(player.toString());
        assertThat(candidates.get(0).path("teamSeasonIds").size()).isEqualTo(2);
        coach(home).send("GET", choices, null, 403, 404);
        assertThat(admin.post(event + "/publish", version("0"), 409).path("code").asText())
                .isEqualTo("MATCH_PARTICIPANT_SIDE_REQUIRED");
        assertField(admin.post(event + "/publish", Map.of("version", "0", "participantSides", List.of(
                Map.of("playerId", player, "teamSeasonId", UUID.randomUUID()))), 400), "participantSides");
        UUID chosen = home.toString().compareTo(away.toString()) > 0 ? home : away;
        var published = admin.post(event + "/publish", Map.of("version", "0", "participantSides", List.of(
                Map.of("playerId", player, "teamSeasonId", chosen))), 200);
        assertThat(published.path("participants").size()).isEqualTo(1);
        assertThat(published.path("participants").get(0).path("teamSeasonId").asText()).isEqualTo(chosen.toString());
    }

    @Test
    void concurrentDraftWritesUseOneVersionAndDiscardAllowsAReplacement() throws Exception {
        UUID home = team(basketball, "Klubový tým", true);
        UUID away = team(basketball, "Externí tým", false);
        UUID format = format(basketball);
        String event =
                create(
                        admin,
                        "MATCH",
                        List.of(home),
                        Map.of(
                                "matchFormatId",
                                format,
                                "homeTeamSeasonId",
                                home,
                                "awayTeamSeasonId",
                                away));
        admin.post(event + "/publish", version("0"), 200);
        clock.at("2026-10-27T17:00:00Z");
        String result = resultPath(event);
        var proposal =
                Map.of(
                        "matchVersion",
                        "0",
                        "correctionReason",
                        REASON,
                        "result",
                        Map.of("decision", "FORFEIT_AWAY", "parts", List.of()));
        admin.get("/auth/csrf", 200);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> admin.send("PUT", result + "/draft", proposal, 200, 409));
            var second =
                    pool.submit(() -> admin.send("PUT", result + "/draft", proposal, 200, 409));
            assertThat(
                            List.of(
                                            first.get(20, TimeUnit.SECONDS),
                                            second.get(20, TimeUnit.SECONDS))
                                    .stream()
                                    .filter(
                                            response ->
                                                    "OPTIMISTIC_LOCK_CONFLICT"
                                                            .equals(response.path("code").asText()))
                                    .count())
                    .isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        var stored = admin.get(result, 200);
        String revision = stored.path("draft").path("id").asText();
        assertThat(stored.path("draft").path("score").path("homeScore").asInt()).isPositive();
        assertThat(
                        admin.send("DELETE", result + "/" + revision, matchVersion("1"), 200)
                                .path("draft")
                                .isNull())
                .isTrue();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT locked_at IS NOT NULL FROM match_formats WHERE id=?",
                                Boolean.class,
                                format))
                .isFalse();
        String replacement =
                admin.put(result + "/draft", draft("2", null, null, 80, 70), 200)
                        .path("draft")
                        .path("id")
                        .asText();
        assertThat(replacement).isNotEqualTo(revision);
        admin.post(result + "/" + replacement + "/confirm", matchVersion("3"), 200);
    }

    @Test
    void changedFormatRequiresResavingDraftButRenamingDoesNot() throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID away = team(football, "Hosté", false);
        UUID format = format(football);
        String formatPath = "/match-formats/" + format;
        String event = create(admin, "MATCH", List.of(home), Map.of(
                "matchFormatId", format, "homeTeamSeasonId", home, "awayTeamSeasonId", away));
        admin.post(event + "/publish", version("0"), 200);
        clock.at("2026-10-27T17:00:00Z");
        String result = resultPath(event);
        String revision = admin.put(result + "/draft", draft("0", null, null, 2, 1), 200)
                .path("draft").path("id").asText();
        String confirmation = result + "/" + revision + "/confirm";

        var config = (ObjectNode) admin.get(formatPath, 200).path("configuration");
        config.put("allowDraw", false);
        admin.put(formatPath, Map.of("version", "0", "name", "Standard", "configuration", config), 200);
        assertThat(admin.post(confirmation, matchVersion("1"), 409).path("code").asText())
                .isEqualTo("RESULT_RULES_CHANGED");
        assertThat(admin.get(result, 200).path("active").isNull()).isTrue();
        assertThat(admin.put(result + "/draft", draft("1", null, null, 2, 1), 200)
                        .path("draft").path("id").asText()).isEqualTo(revision);
        admin.put(formatPath, Map.of("version", "1", "name", "Nový název", "configuration", config), 200);
        admin.post(confirmation, matchVersion("2"), 200);

        admin.post(result + "/annul", Map.of("matchVersion", "3", "supersedesRevisionId", revision,
                "correctionReason", REASON), 200);
        config.put("allowDraw", true);
        assertThat(admin.put(formatPath, Map.of("version", "3", "name", "Nový název", "configuration", config), 409)
                        .path("code").asText()).isEqualTo("CONFIGURATION_LOCKED");
    }

    @Test
    void matchPartsReplaceEarlierDraftPartsAndOpenCorrectionProtectsOfficialResult()
            throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID away = team(football, "Hosté", false);
        String event = create(
                admin,
                "MATCH",
                List.of(home),
                Map.of("matchFormatId", format(football), "homeTeamSeasonId", home,
                        "awayTeamSeasonId", away));
        String result = resultPath(event);
        var firstPart = Map.of("phase", "REGULATION", "homeScore", 1, "awayScore", 0);
        var secondPart = Map.of("phase", "REGULATION", "homeScore", 2, "awayScore", 1);
        var input = new HashMap<>(Map.<String, Object>of(
                "matchVersion", "0",
                "result", Map.of("decision", "REGULAR", "ending", "REGULATION",
                        "parts", List.of(firstPart, secondPart))));
        admin.put(result + "/draft", input, 409);
        admin.post(event + "/publish", version("0"), 200);
        admin.put(result + "/draft", input, 409);
        clock.at("2026-10-27T16:00:00Z");
        assertField(admin.get(result + "?page=-1", 400), "page");
        assertField(admin.get(result + "?size=0", 400), "size");

        var draft = admin.put(result + "/draft", input, 200).path("draft");
        String revision = draft.path("id").asText();
        assertThat(draft.path("score").path("homeScore").asInt()).isEqualTo(3);
        input.put("matchVersion", "1");
        input.put("result", Map.of("decision", "REGULAR", "ending", "REGULATION",
                "parts", List.of(secondPart)));
        var edited = admin.put(result + "/draft", input, 200).path("draft");
        assertThat(edited.path("id").asText()).isEqualTo(revision);
        assertThat(edited.path("parts").size()).isEqualTo(1);
        assertThat(edited.path("score").path("homeScore").asInt()).isEqualTo(2);
        admin.post(result + "/" + UUID.randomUUID() + "/confirm", matchVersion("2"), 404);
        var official =
                admin.post(result + "/" + revision + "/confirm", matchVersion("2"), 200).path("active");
        assertThat(official.path("id").asText()).isEqualTo(revision);
        assertThat(official.path("parts").get(0).path("awayScore").asInt()).isEqualTo(1);
        assertThat(official.path("score").path("homeScore").asInt()).isEqualTo(2);

        var correction = admin.put(result + "/draft", draft("3", revision, REASON, 3, 1), 200);
        assertThat(admin.post(result + "/annul", Map.of(
                        "matchVersion", "4", "supersedesRevisionId", revision,
                        "correctionReason", REASON), 409).path("code").asText())
                .isEqualTo("STATE_CONFLICT");
        String correctionId = correction.path("draft").path("id").asText();
        var afterDiscard = admin.send("DELETE", result + "/" + correctionId, matchVersion("4"), 200);
        assertThat(afterDiscard.path("active")).isEqualTo(official);
        assertThat(afterDiscard.path("draft").isNull()).isTrue();
    }

    @Test
    void statisticsHonorParticipationTypeScopeAndTheHistoricalDefinitionVersion() throws Exception {
        UUID home = team(football, "Klubový tým", true);
        UUID away = team(football, "Externí tým", false);
        UUID format = format(football);
        var coach = coach(home);
        var outsider = coach(team(basketball, "Cizí tým", true));
        var parent = account(person("Rodič"), "USER", "STANDARD");
        UUID childPerson = person("Sportovec");
        UUID player = player(childPerson, home);
        UUID absent = player(person("Nenastoupil"), home);
        grant(parent, player);
        var child = account(childPerson, "USER", "CHILD");
        String definitions = "/statistic-definitions";
        admin.post(definitions, definition(football, "Chybná", "TEXT", "SUM"), 400);
        var goals =
                admin.post(
                        definitions,
                        Map.of(
                                "sportId",
                                football,
                                "specification",
                                Map.of(
                                        "name",
                                        "Góly",
                                        "valueType",
                                        "INTEGER",
                                        "aggregation",
                                        "SUM",
                                        "minValue",
                                        "0")),
                        201);
        var minutes =
                admin.post(definitions, definition(football, "Minuty", "DECIMAL", "AVG"), 201);
        var starter =
                admin.post(
                        definitions,
                        definition(football, "Základní sestava", "BOOLEAN", "COUNT_TRUE"),
                        201);
        var note = admin.post(definitions, definition(football, "Poznámka", "TEXT", "NONE"), 201);
        var points =
                admin.post(
                        definitions,
                        definition(basketball, "Basketbalové body", "INTEGER", "SUM"),
                        201);
        child.get(definitions, 403);
        coach.get(definitions, 403);
        String event =
                create(
                        coach,
                        "MATCH",
                        List.of(home),
                        Map.of(
                                "matchFormatId",
                                format,
                                "homeTeamSeasonId",
                                home,
                                "awayTeamSeasonId",
                                away));
        coach.post(event + "/publish", version("0"), 200);
        clock.at("2026-10-27T17:00:00Z");
        String participant = event + "/participants/" + player + "/attendance";
        coach.put(
                participant, Map.of("version", "0", "attendance", "PRESENT", "played", true), 200);
        coach.put(
                event + "/participants/" + absent + "/attendance",
                Map.of("version", "0", "attendance", "ABSENT", "played", false),
                200);
        String result = resultPath(event);
        assertThat(coach.get(result, 200).path("statisticOptions").path("players").size())
                .isEqualTo(1);
        var proposal = draft("0", null, null, 1, 0);
        proposal.put("statistics", List.of(statValue(absent, goals, "integerValue", "1")));
        coach.put(result + "/draft", proposal, 400);
        proposal.put("statistics", List.of(statValue(player, points, "integerValue", "1")));
        coach.put(result + "/draft", proposal, 400);
        proposal.put("statistics", List.of(statValue(player, goals, "integerValue", "-1")));
        coach.put(result + "/draft", proposal, 400);
        proposal.put(
                "statistics", List.of(statValue(player, minutes, "decimalValue", "1.0000001")));
        coach.put(result + "/draft", proposal, 400);
        proposal.put(
                "statistics",
                List.of(
                        statValue(player, goals, "integerValue", "1"),
                        statValue(player, minutes, "decimalValue", "12.500001"),
                        statValue(player, starter, "booleanValue", false),
                        statValue(player, note, "textValue", "Testovací hodnota")));
        var staged = coach.put(result + "/draft", proposal, 200);
        var revision = staged.path("draft").path("id").asText();
        var goalsId = goals.path("id").asText();
        var rename =
                Map.of(
                        "version",
                        "1",
                        "specification",
                        Map.of(
                                "name",
                                "Vstřelené góly",
                                "valueType",
                                "INTEGER",
                                "aggregation",
                                "SUM",
                                "minValue",
                                "0"));
        admin.post(
                definitions + "/" + goalsId + "/versions",
                Map.of(
                        "version",
                        "1",
                        "specification",
                        Map.of(
                                "name",
                                "Góly",
                                "valueType",
                                "DECIMAL",
                                "aggregation",
                                "SUM",
                                "minValue",
                                "0")),
                409);
        var renamedGoals = admin.post(definitions + "/" + goalsId + "/versions", rename, 200);
        coach.put(
                participant, Map.of("version", "1", "attendance", "PRESENT", "played", false), 200);
        assertThat(
                        coach.post(result + "/" + revision + "/confirm", matchVersion("1"), 409)
                                .path("code")
                                .asText())
                .isEqualTo("RESULT_ATTENDANCE_INCOMPLETE");
        coach.put(
                participant, Map.of("version", "2", "attendance", "PRESENT", "played", true), 200);
        var recordedBefore =
                jdbc.queryForList(
                        "SELECT recorded_by, recorded_at FROM player_match_statistics WHERE"
                            + " result_revision_id=? ORDER BY statistic_definition_id",
                        UUID.fromString(revision));
        clock.at("2026-10-27T17:05:00Z");
        var confirmed = admin.post(result + "/" + revision + "/confirm", matchVersion("1"), 200);
        assertThat(
                        jdbc.queryForList(
                                "SELECT recorded_by, recorded_at FROM player_match_statistics WHERE"
                                    + " result_revision_id=? ORDER BY statistic_definition_id",
                                UUID.fromString(revision)))
                .isEqualTo(recordedBefore);
        assertThat(confirmed.path("active").path("statistics").size()).isEqualTo(4);
        assertThat(confirmed.path("active").path("statistics").get(0).path("name").asText())
                .isEqualTo("Góly");
        assertThat(child.get(result, 200).path("active").path("statistics").size()).isZero();
        String playerStats = "/players/" + player + "/statistics";
        var values = child.get(playerStats + "?seasonId=" + season, 200);
        assertThat(values.path("played").asText()).isEqualTo("1");
        Map<String, String> aggregate = new HashMap<>();
        values.path("values")
                .forEach(v -> aggregate.put(v.path("name").asText(), v.path("value").asText()));
        assertThat(aggregate)
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of(
                                "Vstřelené góly",
                                "1",
                                "Minuty",
                                "12.500001",
                                "Základní sestava",
                                "0"));
        assertThat(parent.get(playerStats, 200).path("played").asText()).isEqualTo("1");
        child.get("/players/" + absent + "/statistics", 404);
        outsider.get(playerStats, 404);
        assertThat(
                        coach.get("/team-seasons/" + home + "/statistics", 200)
                                .path("teamTotals")
                                .path("wins")
                                .asText())
                .isEqualTo("1");
        assertThatThrownBy(
                        () ->
                                jdbc.update(
                                        "UPDATE player_match_statistics SET integer_value=99 WHERE"
                                            + " result_revision_id=? AND statistic_definition_id=?",
                                        UUID.fromString(revision),
                                        UUID.fromString(goalsId)))
                .isInstanceOf(DataIntegrityViolationException.class);
        admin.patch(
                definitions + "/" + goalsId + "/active",
                Map.of("version", renamedGoals.path("version").asText(), "active", false),
                200);
        var correctedDraft = admin.put(result + "/draft", draft("2", revision, REASON, 2, 0), 200);
        String correction = correctedDraft.path("draft").path("id").asText();
        assertThat(correction).isNotEqualTo(revision);
        var corrected = admin.post(result + "/" + correction + "/confirm", matchVersion("3"), 200);
        assertThat(corrected.path("active").path("statistics").valueStream()
                        .filter(stat -> "Góly".equals(stat.path("name").asText()))
                        .map(stat -> stat.path("value").path("integerValue").asText()))
                .containsExactly("1");
        assertThat(child.get(playerStats, 200).path("played").asText()).isEqualTo("1");

        admin.post(
                result + "/annul",
                Map.of(
                        "matchVersion",
                        "4",
                        "supersedesRevisionId",
                        correction,
                        "correctionReason",
                        REASON),
                200);
        assertThat(child.get(playerStats, 200).path("played").asText()).isEqualTo("0");
    }

    @Test
    void statisticCatalogFiltersCountsAndKeepsEarlierSpecificationsOnSeparatePages()
            throws Exception {
        String catalog = "/statistic-definitions";
        var goals = admin.post(catalog, definition(football, "Góly", "INTEGER", "SUM"), 201);
        admin.post(catalog, definition(basketball, "Body", "INTEGER", "SUM"), 201);
        String history = catalog + "/" + goals.path("id").asText() + "/versions";
        var renamed =
                admin.post(
                        history,
                        Map.of(
                                "version", goals.path("version").asText(),
                                "specification",
                                Map.of(
                                        "name", "Vstřelené góly",
                                        "valueType", "INTEGER",
                                        "aggregation", "SUM")),
                        200);

        assertThat(admin.get(catalog, 200).path("totalElements").asText()).isEqualTo("2");
        var footballPage = admin.get(catalog + "?sportId=" + football + "&size=1", 200);
        assertThat(footballPage.path("totalElements").asText()).isEqualTo("1");
        assertThat(footballPage.path("items").get(0)).isEqualTo(renamed);
        var newest = admin.get(history + "?page=0&size=1", 200);
        var older = admin.get(history + "?page=1&size=1", 200);
        assertThat(newest.path("totalElements").asText()).isEqualTo("2");
        assertThat(newest.path("items").get(0)).isEqualTo(renamed.path("current"));
        assertThat(older.path("items").get(0)).isEqualTo(goals.path("current"));
        admin.get(history + "?page=-1", 400);
        admin.get(catalog + "?size=101", 400);
        admin.get(catalog + "/" + UUID.randomUUID() + "/versions", 404);
        account(person("Člen"), "USER", "STANDARD").get(history, 403);
    }

    @Test
    void inactiveStatisticCannotBeAddedToNewResultEvenWithItsCurrentVersion() throws Exception {
        UUID home = team(football, "Klubový tým", true);
        UUID away = team(football, "Externí tým", false);
        UUID player = player(person("Sportovec"), home);
        String event =
                create(
                        admin,
                        "MATCH",
                        List.of(home),
                        Map.of(
                                "matchFormatId", format(football),
                                "homeTeamSeasonId", home,
                                "awayTeamSeasonId", away));
        admin.post(event + "/publish", version("0"), 200);
        clock.at("2026-10-27T17:00:00Z");
        admin.put(
                event + "/participants/" + player + "/attendance",
                Map.of("version", "0", "attendance", "PRESENT", "played", true),
                200);

        var goals =
                admin.post(
                        "/statistic-definitions",
                        definition(football, "Góly", "INTEGER", "SUM"),
                        201);
        String activity = "/statistic-definitions/" + goals.path("id").asText() + "/active";
        String initialVersion = goals.path("version").asText();
        var disabled = admin.patch(activity, Map.of("version", initialVersion, "active", false), 200);
        assertThat(disabled.path("active").asBoolean()).isFalse();
        assertThat(disabled.path("current")).isEqualTo(goals.path("current"));
        assertThat(admin.patch(activity, Map.of("version", initialVersion, "active", true), 409)
                        .path("code").asText())
                .isEqualTo("OPTIMISTIC_LOCK_CONFLICT");
        String disabledVersion = disabled.path("version").asText();
        assertThat(admin.patch(activity, Map.of("version", disabledVersion, "active", false), 200))
                .isEqualTo(disabled);

        String result = resultPath(event);
        var proposal = draft("0", null, null, 1, 0);
        proposal.put("statistics", List.of(statValue(player, goals, "integerValue", "1")));
        var available = admin.get(result, 200).path("statisticOptions").path("definitions");
        assertThat(available.isArray()).isTrue();
        assertThat(available.size()).isZero();
        admin.put(result + "/draft", proposal, 400);
        assertThat(admin.get(result, 200).path("draft").isNull()).isTrue();

        var enabled = admin.patch(activity, Map.of("version", disabledVersion, "active", true), 200);
        assertThat(enabled.path("active").asBoolean()).isTrue();
        assertThat(admin.put(result + "/draft", proposal, 200)
                        .path("draft").path("statistics").size())
                .isEqualTo(1);
    }

    @Test
    void aggregatesMultipleOfficialMatchesAndReplacesTheCorrectedSample() throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID away = team(football, "Hosté", false);
        UUID player = player(person("Hráč"), home);
        var match = Map.<String, Object>of(
                "matchFormatId", format(football), "homeTeamSeasonId", home, "awayTeamSeasonId", away);
        var definitions = new ArrayList<JsonNode>();
        for (String aggregation : List.of("AVG", "MIN", "MAX", "COUNT")) {
            definitions.add(admin.post("/statistic-definitions",
                    definition(football, aggregation, "DECIMAL", aggregation), 201));
        }

        var matches = new ArrayList<String>();
        for (int i = 0; i < 3; i++) {
            String event = create(admin, "MATCH", List.of(home), match);
            admin.post(event + "/publish", version("0"), 200);
            matches.add(event);
        }
        clock.at("2026-10-27T17:00:00Z");
        var revisions = new ArrayList<String>();
        for (String event : matches) {
            admin.put(event + "/participants/" + player + "/attendance",
                    Map.of("version", "0", "attendance", "PRESENT", "played", true), 200);
            String value = switch (revisions.size()) {
                case 0 -> "0";
                case 1 -> "3.5";
                default -> null;
            };
            revisions.add(confirmStatisticResult(event, player, definitions, value, "0", null));
        }
        String playerStats = "/players/" + player + "/statistics?seasonId=" + season;
        String teamStats = "/team-seasons/" + home + "/statistics";
        var expected = Map.of("AVG", "1.75", "MIN", "0", "MAX", "3.5", "COUNT", "2");
        assertAggregates(playerStats, expected);
        assertAggregates(teamStats, expected);

        confirmStatisticResult(matches.get(1), player, definitions, "2.5", "2", revisions.get(1));
        var corrected = Map.of("AVG", "1.25", "MIN", "0", "MAX", "2.5", "COUNT", "2");
        assertAggregates(playerStats, corrected);
        assertAggregates(teamStats, corrected);
    }

    private String confirmStatisticResult(String event, UUID player, List<JsonNode> definitions,
            String value, String version, String previous) throws Exception {
        var proposal = draft(version, previous, previous == null ? null : REASON, 1, 0);
        if (value != null) {
            proposal.put("statistics", definitions.stream()
                    .map(definition -> statValue(player, definition, "decimalValue", value)).toList());
        }
        String result = resultPath(event);
        var saved = admin.put(result + "/draft", proposal, 200);
        String revision = saved.path("draft").path("id").asText();
        admin.post(result + "/" + revision + "/confirm",
                matchVersion(saved.path("matchVersion").asText()), 200);
        return revision;
    }

    private void assertAggregates(String path, Map<String, String> expected) throws Exception {
        var stats = admin.get(path, 200);
        assertThat(stats.path("played").asText()).isEqualTo("3");
        var values = stats.path("values").valueStream().toList();
        assertThat(values).hasSize(expected.size()).allSatisfy(value ->
                assertThat(value.path("sampleCount").asText()).isEqualTo("2"));
        assertThat(values).extracting(value -> value.path("aggregation").asText())
                .containsExactlyInAnyOrderElementsOf(expected.keySet());
        assertThat(values).allSatisfy(value -> assertThat(value.path("value").asText())
                .isEqualTo(expected.get(value.path("aggregation").asText())));
    }

    @Test
    void failedDeliveryRollsBackEventPublicationAndAllowsRetry() throws Exception {
        UUID home = team(football, "Klubový tým", true);
        Browser member = account(person("Hráč"), "USER", "STANDARD");
        player(member.person, home);
        String event = create(admin, "TRAINING", List.of(home), null);
        jdbc.execute("""
                ALTER TABLE notification_deliveries
                ADD CONSTRAINT test_reject_event_delivery CHECK (false) NOT VALID
                """);
        try {
            assertThat(admin.post(event + "/publish", version("0"), 409).path("code").asText())
                    .isEqualTo("CONFLICT");
        } finally {
            jdbc.execute("ALTER TABLE notification_deliveries DROP CONSTRAINT test_reject_event_delivery");
        }

        var draft = admin.get(event, 200);
        assertThat(draft.path("event").path("status").asText()).isEqualTo("DRAFT");
        assertThat(draft.path("event").path("version").asText()).isEqualTo("0");
        assertThat(draft.path("participants").size()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action='EVENT_PUBLISHED'",
                Long.class)).isZero();
        member.get(event, 404);

        var published = admin.post(event + "/publish", version("0"), 200);
        assertThat(published.path("participants").size()).isEqualTo(1);
        assertThat(member.get("/notifications/unread-count", 200).path("count").asInt()).isEqualTo(1);
    }

    @Test
    void failedAuditRollsBackResultConfirmationAndAllowsRetry() throws Exception {
        UUID home = team(football, "Domácí", true);
        UUID away = team(football, "Hosté", false);
        UUID format = format(football);
        String event = create(admin, "MATCH", List.of(home), Map.of(
                "matchFormatId", format, "homeTeamSeasonId", home, "awayTeamSeasonId", away));
        admin.post(event + "/publish", version("0"), 200);
        clock.at("2026-10-27T17:00:00Z");
        String result = resultPath(event);
        String revision = admin.put(result + "/draft", draft("0", null, null, 2, 1), 200)
                .path("draft").path("id").asText();
        String confirm = result + "/" + revision + "/confirm";
        jdbc.execute("""
                ALTER TABLE audit_log
                ADD CONSTRAINT test_reject_result_audit CHECK (action <> 'MATCH_RESULT_CONFIRMED') NOT VALID
                """);
        try {
            assertThat(admin.post(confirm, matchVersion("1"), 409).path("code").asText())
                    .isEqualTo("CONFLICT");
        } finally {
            jdbc.execute("ALTER TABLE audit_log DROP CONSTRAINT test_reject_result_audit");
        }

        var after = admin.get(result, 200);
        assertThat(after.path("active").isNull()).isTrue();
        assertThat(after.path("draft").path("id").asText()).isEqualTo(revision);
        assertThat(admin.get(event, 200).path("event").path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(jdbc.queryForObject("SELECT locked_at IS NULL FROM match_formats WHERE id=?",
                Boolean.class, format)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action='EVENT_COMPLETED'",
                Long.class)).isZero();

        var confirmed = admin.post(confirm, matchVersion("1"), 200);
        assertThat(confirmed.path("active").path("id").asText()).isEqualTo(revision);
        assertThat(admin.get(event, 200).path("event").path("status").asText()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action='MATCH_RESULT_CONFIRMED'",
                Long.class)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eventCreationAndSeasonArchiveCannotBothCommit(boolean archiveFirst) throws Exception {
        UUID home = team(football, "Klubový tým", true);
        String archive = "/seasons/" + season + "/archive";
        var body = body("TRAINING", List.of(home), null);
        var request = json.convertValue(body, EventDtos.Create.class);

        if (archiveFirst) {
            DatabaseRace.commitFirst(jdbc, transactions, () -> teams.archiveSeason(admin.id, season),
                    () -> admin.post("/events", body, 409));
        } else {
            var failure = DatabaseRace.commitFirst(jdbc, transactions, () -> events.create(admin.id, request),
                    () -> admin.post(archive, Map.of(), 409));
            assertThat(failure.path("code").asText()).isEqualTo("SEASON_HAS_OPEN_EVENTS");
        }

        assertThat(jdbc.queryForObject("SELECT archived FROM seasons WHERE id=?", Boolean.class, season))
                .isEqualTo(archiveFirst);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM events WHERE season_id=? AND status='DRAFT'",
                Long.class, season)).isEqualTo(archiveFirst ? 0L : 1L);
    }

    private static void assertField(JsonNode error, String field) {
        assertThat(error.path("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(error.path("fieldErrors").valueStream().map(item -> item.path("field").asText()))
                .containsExactly(field);
    }

    private static Map<String, Object> definition(
            UUID sport, String name, String type, String aggregation) {
        return Map.of(
                "sportId",
                sport,
                "specification",
                Map.of("name", name, "valueType", type, "aggregation", aggregation));
    }

    private static Map<String, Object> statValue(
            UUID player, JsonNode definition, String field, Object value) {
        return Map.of(
                "playerId",
                player,
                "statisticDefinitionId",
                definition.path("id").asText(),
                "statisticDefinitionVersionId",
                definition.path("current").path("id").asText(),
                field,
                value);
    }

    private UUID id(String sql, Object... values) {
        UUID id = UUID.randomUUID();
        var args = new ArrayList<Object>();
        args.add(id);
        args.addAll(Arrays.asList(values));
        jdbc.update(sql, args.toArray());
        return id;
    }

    private UUID person(String name) {
        return id(
                "INSERT INTO persons(id,first_name,last_name,birth_date) VALUES (?,?,'Test',DATE"
                    + " '2000-01-01')",
                name);
    }

    private Browser account(UUID person, String role, String type) throws Exception {
        String username = "event-" + UUID.randomUUID();
        UUID user =
                id(
                        """
                        INSERT INTO users(id,person_id,username,password_hash,role,account_type,created_at,updated_at)
                        VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                        """,
                        person,
                        username,
                        encoder.encode(PASSWORD),
                        role,
                        type);
        var browser = new Browser(person, user);
        browser.post("/auth/login", Map.of("username", username, "password", PASSWORD), 200);
        return browser;
    }

    private UUID team(UUID sport, String name, boolean own) {
        UUID team =
                id(
                        "INSERT INTO teams(id,sport_id,name,is_club_team) VALUES (?,?,?,?)",
                        sport,
                        name,
                        own);
        return id(
                "INSERT INTO team_seasons(id,team_id,season_id,display_name) VALUES (?,?,?,?)",
                team,
                season,
                name);
    }

    private UUID player(UUID person, UUID team) {
        UUID player = id("INSERT INTO player_profiles(id,person_id) VALUES (?,?)", person);
        id(
                "INSERT INTO player_team_memberships(id,team_season_id,player_id,valid_from) VALUES"
                    + " (?,?,?,DATE '2026-09-01')",
                team,
                player);
        return player;
    }

    private Browser coach(UUID team) throws Exception {
        Browser coach = account(person("Trenér"), "USER", "STANDARD");
        id(
                "INSERT INTO coach_team_memberships(id,team_season_id,coach_user_id,valid_from)"
                    + " VALUES (?,?,?,DATE '2026-09-01')",
                team,
                coach.id);
        return coach;
    }

    private void grant(Browser parent, UUID player) throws Exception {
        admin.put(
                "/players/" + player + "/guardians/" + parent.person,
                Map.of("reason", REASON),
                200);
    }

    private UUID format(UUID sport) {
        return id(
                "INSERT INTO match_formats(id,sport_id,name,score_mode,allow_draw,period_label)"
                    + " VALUES (?,?,'Standard','SUM_SCORE',TRUE,'Poločas')",
                sport);
    }

    private Map<String, Object> match(UUID round, UUID format, UUID home, UUID away) {
        return Map.of(
                "competitionSeasonId",
                round,
                "matchFormatId",
                format,
                "homeTeamSeasonId",
                home,
                "awayTeamSeasonId",
                away);
    }

    private Map<String, Object> body(String type, List<UUID> teams, Map<String, Object> match) {
        var body =
                new HashMap<String, Object>(
                        Map.of(
                                "seasonId",
                                season,
                                "type",
                                type,
                                "teamSeasonIds",
                                teams,
                                "schedule",
                                schedule("Testovací akce")));
        if (match != null) {
            body.put("match", match);
        }
        return body;
    }

    private String create(Browser actor, String type, List<UUID> teams, Map<String, Object> match)
            throws Exception {
        return "/events/"
                + actor.post("/events", body(type, teams, match), 201)
                        .path("event")
                        .path("id")
                        .asText();
    }

    private static Map<String, String> schedule(String title) {
        return Map.of(
                "title",
                title,
                "startsAt",
                "2026-10-27T15:00:00Z",
                "endsAt",
                "2026-10-27T16:00:00Z",
                "availabilityDeadline",
                "2026-10-26T18:00:00Z");
    }

    private static Map<String, String> version(String version) {
        return Map.of("version", version);
    }

    private static Map<String, String> matchVersion(String value) {
        return Map.of("matchVersion", value);
    }

    private static String resultPath(String event) {
        return event.replace("/events/", "/matches/") + "/result-revisions";
    }

    private static Map<String, Object> draft(
            String version, String base, String reason, int home, int away) {
        var draft = new HashMap<String, Object>();
        draft.put("matchVersion", version);
        draft.put("supersedesRevisionId", base);
        draft.put("correctionReason", reason);
        draft.put(
                "result",
                Map.of(
                        "decision",
                        "REGULAR",
                        "ending",
                        "REGULATION",
                        "homeScore",
                        home,
                        "awayScore",
                        away,
                        "parts",
                        List.of()));
        return draft;
    }

    private static Map<String, Object> nomination(
            String version, UUID player, String row, String nomination) {
        return Map.of(
                "version",
                version,
                "entries",
                List.of(Map.of("playerId", player, "version", row, "nomination", nomination)));
    }

    private final class Browser {
        private final UUID person;
        private final UUID id;
        private final HttpClient client =
                HttpClient.newBuilder()
                        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                        .build();

        Browser(UUID person, UUID id) {
            this.person = person;
            this.id = id;
        }

        JsonNode get(String path, int status) throws Exception {
            return send("GET", path, null, status);
        }

        JsonNode post(String path, Object body, int status) throws Exception {
            return send("POST", path, body, status);
        }

        JsonNode put(String path, Object body, int status) throws Exception {
            return send("PUT", path, body, status);
        }

        JsonNode patch(String path, Object body, int status) throws Exception {
            return send("PATCH", path, body, status);
        }

        private JsonNode send(String method, String path, Object body, int... statuses)
                throws Exception {
            var request =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api" + path))
                            .timeout(Duration.ofSeconds(10));
            if (body == null) {
                request.GET();
            } else {
                JsonNode csrf = get("/auth/csrf", 200);
                request.header("Content-Type", "application/json")
                        .header(csrf.path("headerName").asText(), csrf.path("token").asText())
                        .method(
                                method,
                                HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            }
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(statuses)
                    .as("%s %s: %s", method, path, response.body())
                    .contains(response.statusCode());
            return response.statusCode() == 204 ? null : json.readTree(response.body());
        }
    }
}
