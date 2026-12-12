package cz.jpmad.springprojecttemplate;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class MatchEventTeamsMigrationTests {
    @Container final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    private static final String INSERT_TEAM = "INSERT INTO event_teams(event_id,team_season_id) VALUES (?,?)";
    private static final String DELETE_TEAM = "DELETE FROM event_teams WHERE event_id=? AND team_season_id=?";
    private static final String INSERT_MATCH = """
            INSERT INTO matches(event_id,match_format_id,home_team_season_id,away_team_season_id)
            VALUES (?,?,?,?)
            """;

    @Test
    void checksExistingDataAndRejectsDriftWhileAllowingValidTransactions() {
        var fixture = new Fixture();
        UUID event = fixture.event("MATCH");
        fixture.db.update(INSERT_TEAM, event, fixture.home);
        fixture.db.update(INSERT_MATCH, event, fixture.format, fixture.home, fixture.external);

        // V17 commits the inconsistent row. The upgrade refuses to silently rewrite it.
        fixture.db.update(INSERT_TEAM, event, fixture.other);
        assertThatThrownBy(() -> fixture.migrate(null))
                .isInstanceOf(FlywayException.class).hasMessageContaining("Event teams do not match");
        assertThat(fixture.eventTeams(event)).containsExactlyInAnyOrder(fixture.home, fixture.other);
        fixture.db.update(DELETE_TEAM, event, fixture.other);

        fixture.migrate(null);
        assertThat(fixture.eventTeams(event)).containsExactly(fixture.home);
        assertThatThrownBy(() -> fixture.db.update(INSERT_TEAM, event, fixture.other))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("Event teams do not match");
        assertThatThrownBy(() -> fixture.db.update(DELETE_TEAM, event, fixture.home))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("Event teams do not match");

        UUID training = fixture.event("TRAINING");
        fixture.db.update(INSERT_TEAM, training, fixture.other);
        assertThatThrownBy(() -> fixture.db.update(
                "UPDATE event_teams SET event_id=? WHERE event_id=? AND team_season_id=?",
                event, training, fixture.other)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> fixture.db.update(
                "UPDATE event_teams SET event_id=? WHERE event_id=? AND team_season_id=?",
                training, event, fixture.home)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(fixture.eventTeams(event)).containsExactly(fixture.home);
        assertThat(fixture.eventTeams(training)).containsExactly(fixture.other);

        var tx = new TransactionTemplate(new JdbcTransactionManager(fixture.dataSource));
        tx.executeWithoutResult(status -> {
            fixture.db.update(DELETE_TEAM, event, fixture.home);
            fixture.db.update(INSERT_TEAM, event, fixture.home);
        });
        tx.executeWithoutResult(status -> {
            fixture.db.update("DELETE FROM matches WHERE event_id=?", event);
            fixture.db.update(DELETE_TEAM, event, fixture.home);
            fixture.db.update("DELETE FROM events WHERE id=?", event);
        });
        assertThat(fixture.eventTeams(event)).isEmpty();
    }

    @Test
    void rechecksBothWriteOrdersWhenTwoTransactionsStartWithNoMatch() throws Exception {
        var fixture = new Fixture();
        fixture.migrate(null);
        for (boolean matchFirst : new boolean[]{true, false}) {
            UUID event = fixture.event("MATCH");
            fixture.db.update(INSERT_TEAM, event, fixture.home);
            try (Connection match = fixture.dataSource.getConnection();
                    Connection extraTeam = fixture.dataSource.getConnection()) {
                match.setAutoCommit(false);
                extraTeam.setAutoCommit(false);
                execute(match, INSERT_MATCH, event, fixture.format, fixture.home, fixture.external);
                execute(extraTeam, INSERT_TEAM, event, fixture.other);

                Connection first = matchFirst ? match : extraTeam;
                Connection second = matchFirst ? extraTeam : match;
                first.commit();
                assertThatThrownBy(second::commit).isInstanceOfSatisfying(SQLException.class,
                        error -> assertThat(error.getSQLState()).isEqualTo("23514"));
                second.rollback();
            }
            if (matchFirst) {
                assertThat(fixture.eventTeams(event)).containsExactly(fixture.home);
            } else {
                assertThat(fixture.eventTeams(event)).containsExactlyInAnyOrder(fixture.home, fixture.other);
            }
            assertThat(fixture.db.queryForObject("SELECT count(*) FROM matches WHERE event_id=?", Long.class, event))
                    .isEqualTo(matchFirst ? 1L : 0L);
        }
    }

    private static void execute(Connection connection, String sql, UUID... values) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setObject(i + 1, values[i]);
            }
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private final class Fixture {
        private final DriverManagerDataSource dataSource = new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        private final JdbcTemplate db = new JdbcTemplate(dataSource);
        private final UUID season;
        private final UUID actor;
        private final UUID format;
        private final UUID home;
        private final UUID other;
        private final UUID external;

        private Fixture() {
            migrate("17");
            UUID sport = insert("INSERT INTO sports(id,code,name) VALUES (?,'TEST','Test')");
            season = insert("""
                    INSERT INTO seasons(id,name,starts_on,ends_on)
                    VALUES (?,'Test',DATE '2026-01-01',DATE '2027-01-01')
                    """);
            actor = insert("""
                    INSERT INTO users(id,username,password_hash,role,created_at,updated_at)
                    VALUES (?,'migration-user','fixture','USER',now(),now())
                    """);
            format = insert("""
                    INSERT INTO match_formats(id,sport_id,name,score_mode,allow_draw,period_label)
                    VALUES (?,?,'Test','SUM_SCORE',true,'Period')
                    """, sport);
            home = team(sport, "Home", true);
            other = team(sport, "Other", true);
            external = team(sport, "External", false);
        }

        private UUID team(UUID sport, String name, boolean club) {
            UUID team = insert("INSERT INTO teams(id,sport_id,name,is_club_team) VALUES (?,?,?,?)", sport, name, club);
            return insert("INSERT INTO team_seasons(id,team_id,season_id,display_name) VALUES (?,?,?,?)",
                    team, season, name);
        }

        private UUID event(String type) {
            return insert("""
                    INSERT INTO events(id,season_id,type,title,starts_at,ends_at,created_by)
                    VALUES (?,?,?,'Test',TIMESTAMPTZ '2026-06-02 12:00Z',TIMESTAMPTZ '2026-06-02 13:00Z',?)
                    """, season, type, actor);
        }

        private List<UUID> eventTeams(UUID event) {
            return db.queryForList("SELECT team_season_id FROM event_teams WHERE event_id=?", UUID.class, event);
        }

        private UUID insert(String sql, Object... rest) {
            UUID id = UUID.randomUUID();
            Object[] args = new Object[rest.length + 1];
            args[0] = id;
            System.arraycopy(rest, 0, args, 1, rest.length);
            db.update(sql, args);
            return id;
        }

        private void migrate(String version) {
            var configuration = Flyway.configure()
                    .dataSource(dataSource);
            if (version != null) {
                configuration.target(version);
            }
            configuration.load().migrate();
        }
    }
}
