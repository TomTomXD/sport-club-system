package cz.jpmad.springprojecttemplate.repository;

import cz.jpmad.springprojecttemplate.api.event.EventDtos.EligiblePlayer;
import cz.jpmad.springprojecttemplate.api.event.EventDtos.Page;
import cz.jpmad.springprojecttemplate.api.statistic.StatisticDtos.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

@Repository
@RequiredArgsConstructor
public class StatisticRepository {
    private final NamedParameterJdbcTemplate jdbc;

    private static final String DEFINITIONS =
            """
            FROM statistic_definitions d JOIN sports s ON s.id=d.sport_id
            JOIN LATERAL (
                SELECT * FROM statistic_definition_versions WHERE statistic_definition_id=d.id
                ORDER BY revision DESC LIMIT 1
            ) v ON TRUE
            """;
    private static final String DEFINITION_COLUMNS =
            "SELECT d.*, s.name AS sport_name,v.id AS version_id,v.revision,"
                    + "v.name,v.value_type,v.aggregation,v.unit,v.min_value,v.max_value ";
    private static final RowMapper<Definition> DEFINITION =
            (r, n) ->
                    new Definition(
                            id(r, "id"),
                            id(r, "sport_id"),
                            r.getString("sport_name"),
                            r.getString("version"),
                            r.getBoolean("active"),
                            r.getObject("locked_at", OffsetDateTime.class),
                            new DefinitionVersion(
                                    id(r, "version_id"), r.getInt("revision"), spec(r)));
    private static final String APPEARANCES =
            """
            SELECT p.result_revision_id,p.player_id
            FROM match_result_players p
            JOIN official_match_results r ON r.result_revision_id=p.result_revision_id AND r.event_id=p.event_id
            WHERE p.played
                AND (CAST(:player AS uuid) IS NULL OR p.player_id=:player)
                AND (CAST(:team AS uuid) IS NULL OR p.team_season_id=:team)
                AND (CAST(:season AS uuid) IS NULL OR r.season_id=:season)
            """;
    private static final String TEAM_FILTER = " AND p.team_season_id IN (:allowed)";

    public Page<Definition> list(UUID sport, int page, int size) {
        String filter = sport == null ? "" : " WHERE d.sport_id=:sport";
        var args = new MapSqlParameterSource("sport", sport);
        long count =
                jdbc.queryForObject("SELECT count(*) " + DEFINITIONS + filter, args, Long.class);
        var items =
                jdbc.query(
                        DEFINITION_COLUMNS
                                + DEFINITIONS
                                + filter
                                + " ORDER BY v.name,d.id LIMIT :size OFFSET :offset",
                        args.addValue("size", size).addValue("offset", (long) page * size),
                        DEFINITION);
        return new Page<>(items, page, size, count);
    }

    public List<Definition> activeForSport(UUID sport) {
        return jdbc.query(
                DEFINITION_COLUMNS
                        + DEFINITIONS
                        + " WHERE d.sport_id=:sport AND d.active ORDER BY v.name,d.id",
                new MapSqlParameterSource("sport", sport),
                DEFINITION);
    }

    public Definition get(UUID id) {
        return jdbc
                .query(DEFINITION_COLUMNS + DEFINITIONS + " WHERE d.id=:id", params(id), DEFINITION)
                .stream()
                .findFirst()
                .orElseThrow(NoSuchElementException::new);
    }

    public Optional<Specification> version(UUID definition, UUID version) {
        return jdbc
                .query(
                        "SELECT * FROM statistic_definition_versions WHERE id=:id AND"
                            + " statistic_definition_id=:definition",
                        params(version).addValue("definition", definition),
                        (r, n) -> spec(r))
                .stream()
                .findFirst();
    }

    public Page<DefinitionVersion> versions(UUID id, int page, int size) {
        var args = params(id);
        long count =
                jdbc.queryForObject(
                        "SELECT count(*) FROM statistic_definition_versions WHERE"
                            + " statistic_definition_id=:id",
                        args,
                        Long.class);
        var items =
                jdbc.query(
                        """
                        SELECT * FROM statistic_definition_versions WHERE statistic_definition_id=:id ORDER BY revision DESC LIMIT :size OFFSET :offset
                        """,
                        args.addValue("size", size).addValue("offset", (long) page * size),
                        (r, n) ->
                                new DefinitionVersion(
                                        r.getObject("id", UUID.class),
                                        r.getInt("revision"),
                                        spec(r)));
        return new Page<>(items, page, size, count);
    }

    public void create(UUID id, UUID sport) {
        jdbc.update(
                "INSERT INTO statistic_definitions(id,sport_id) VALUES (:id,:sport)",
                params(id).addValue("sport", sport));
    }

    public void append(UUID id, int revision, Specification spec, UUID actor, OffsetDateTime now) {
        jdbc.update(
                """
                INSERT INTO statistic_definition_versions(id,statistic_definition_id,revision,name,value_type,aggregation,
                    unit,min_value,max_value,created_by,created_at)
                VALUES (:id,:definition,:revision,:name,:type,:aggregation,:unit,:min,:max,:actor,:now)
                """,
                params(UUID.randomUUID())
                        .addValue("definition", id)
                        .addValue("revision", revision)
                        .addValue("name", spec.name())
                        .addValue("type", spec.valueType().name())
                        .addValue("aggregation", spec.aggregation().name())
                        .addValue("unit", spec.unit())
                        .addValue("min", decimal(spec.minValue()))
                        .addValue("max", decimal(spec.maxValue()))
                        .addValue("actor", actor)
                        .addValue("now", now));
    }

    public void activate(UUID id, boolean active) {
        jdbc.update(
                "UPDATE statistic_definitions SET version=version+1,active=:active WHERE id=:id",
                params(id).addValue("active", active));
    }

    public List<EligiblePlayer> eligible(UUID event, LocalDate day) {
        return jdbc.query(
                """
                SELECT p.player_id,concat_ws(' ',person.first_name,person.last_name) AS name
                FROM event_participants p JOIN player_profiles pp ON pp.id=p.player_id JOIN persons person ON person.id=pp.person_id
                WHERE p.event_id=:id AND p.played AND p.withdrawn_at IS NULL AND p.attendance IN ('PRESENT','LATE')
                  AND EXISTS (SELECT 1 FROM player_team_memberships m WHERE m.player_id=p.player_id AND m.team_season_id=p.team_season_id
                      AND m.valid_from<=:day AND (m.valid_to IS NULL OR m.valid_to>:day))
                ORDER BY person.last_name,person.first_name,p.player_id
                """,
                params(event).addValue("day", day),
                (r, n) -> new EligiblePlayer(id(r, "player_id"), r.getString("name")));
    }

    public List<Recorded> recorded(UUID revision) {
        return recorded(List.of(revision)).getOrDefault(revision, List.of());
    }

    public Map<UUID, List<Recorded>> recorded(List<UUID> revisions) {
        if (revisions.isEmpty()) {
            return Map.of();
        }
        Map<UUID, List<Recorded>> rows = new HashMap<>();
        jdbc.query(
                """
                SELECT x.*,v.name,v.value_type,v.unit,concat_ws(' ',p.first_name,p.last_name) AS player_name
                FROM player_match_statistics x JOIN player_profiles player ON player.id=x.player_id
                JOIN persons p ON p.id=player.person_id
                JOIN statistic_definition_versions v ON v.id=x.statistic_definition_version_id
                WHERE x.result_revision_id IN (:ids) ORDER BY x.player_id,v.name,x.statistic_definition_id
                """,
                new MapSqlParameterSource("ids", revisions),
                (r) -> {
                    var value =
                            new Recorded(
                                    new Input(
                                            id(r, "player_id"),
                                            id(r, "statistic_definition_id"),
                                            id(r, "statistic_definition_version_id"),
                                            r.getString("integer_value"),
                                            wire(r.getBigDecimal("decimal_value")),
                                            r.getObject("boolean_value", Boolean.class),
                                            r.getString("text_value")),
                                    r.getString("player_name"),
                                    r.getString("name"),
                                    ValueType.valueOf(r.getString("value_type")),
                                    r.getString("unit"));
                    rows.computeIfAbsent(id(r, "result_revision_id"), key -> new ArrayList<>())
                            .add(value);
                });
        return rows;
    }

    public void clear(UUID revision) {
        jdbc.update(
                "DELETE FROM player_match_statistics WHERE result_revision_id=:id",
                params(revision));
    }

    public void write(UUID revision, List<Input> values, UUID actor, OffsetDateTime now) {
        if (values.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(
                """
                INSERT INTO player_match_statistics(result_revision_id,player_id,statistic_definition_id,statistic_definition_version_id,
                  integer_value,decimal_value,boolean_value,text_value,recorded_by,recorded_at)
                VALUES (:id,:player,:definition,:version,:integer,:decimal,:boolean,:text,:actor,:now)
                """,
                values.stream()
                        .map(
                                value ->
                                        params(revision)
                                                .addValue("player", value.playerId())
                                                .addValue(
                                                        "definition", value.statisticDefinitionId())
                                                .addValue(
                                                        "version",
                                                        value.statisticDefinitionVersionId())
                                                .addValue(
                                                        "integer",
                                                        value.integerValue() == null
                                                                ? null
                                                                : Long.valueOf(
                                                                        value.integerValue()))
                                                .addValue("decimal", decimal(value.decimalValue()))
                                                .addValue("boolean", value.booleanValue())
                                                .addValue("text", value.textValue())
                                                .addValue("actor", actor)
                                                .addValue("now", now))
                        .toArray(MapSqlParameterSource[]::new));
        jdbc.update(
                "UPDATE statistic_definitions SET locked_at=:now,version=version+1 WHERE id IN"
                    + " (:ids) AND locked_at IS NULL",
                new MapSqlParameterSource(
                                "ids",
                                values.stream()
                                        .map(Input::statisticDefinitionId)
                                        .distinct()
                                        .toList())
                        .addValue("now", now));
    }

    public record Scope(UUID player, UUID team, UUID season, List<UUID> allowedTeams) {
        MapSqlParameterSource parameters() {
            var args =
                    new MapSqlParameterSource("player", player)
                            .addValue("team", team)
                            .addValue("season", season);
            if (allowedTeams != null) {
                args.addValue("allowed", allowedTeams);
            }
            return args;
        }

        String appearances() {
            return APPEARANCES + (allowedTeams == null ? "" : TEAM_FILTER);
        }
    }

    public List<UUID> playerSports(Scope scope) {
        return jdbc.queryForList(
                """
                SELECT DISTINCT t.sport_id FROM player_team_memberships p JOIN team_seasons ts ON ts.id=p.team_season_id
                JOIN teams t ON t.id=ts.team_id
                WHERE p.player_id=:player AND (CAST(:season AS uuid) IS NULL OR ts.season_id=:season)
                """
                        + (scope.allowedTeams() == null ? "" : TEAM_FILTER),
                scope.parameters(),
                UUID.class);
    }

    public List<StatisticSeason> playerSeasons(Scope scope) {
        return jdbc.query(
                """
                SELECT DISTINCT s.id,s.name,s.starts_on FROM player_team_memberships p
                JOIN team_seasons ts ON ts.id=p.team_season_id JOIN seasons s ON s.id=ts.season_id
                WHERE p.player_id=:player
                """
                        + (scope.allowedTeams() == null ? "" : TEAM_FILTER)
                        + " ORDER BY s.starts_on DESC,s.name,s.id",
                scope.parameters(),
                (r, n) -> new StatisticSeason(id(r, "id"), r.getString("name")));
    }

    public String played(Scope scope) {
        return jdbc.queryForObject(
                "SELECT count(*)::text FROM (" + scope.appearances() + ") appearances",
                scope.parameters(),
                String.class);
    }

    public List<Aggregate> aggregate(Scope scope, List<UUID> sports) {
        if (sports.isEmpty()) {
            return List.of();
        }
        return jdbc.query(
                "WITH appearances AS ("
                        + scope.appearances()
                        + "), visible AS ("
                        + """
                                SELECT x.* FROM player_match_statistics x
                                JOIN appearances a ON a.result_revision_id=x.result_revision_id AND a.player_id=x.player_id
                                )
                                SELECT d.id,v.name,s.name AS sport_name,v.value_type,v.aggregation,v.unit,count(x.statistic_definition_id)::text AS samples,
                                CASE v.aggregation
                                    WHEN 'SUM' THEN COALESCE(sum(COALESCE(x.integer_value::numeric,x.decimal_value)),0)
                                    WHEN 'AVG' THEN avg(COALESCE(x.integer_value::numeric,x.decimal_value))
                                    WHEN 'MIN' THEN min(COALESCE(x.integer_value::numeric,x.decimal_value))
                                    WHEN 'MAX' THEN max(COALESCE(x.integer_value::numeric,x.decimal_value))
                                    WHEN 'COUNT' THEN count(x.statistic_definition_id)::numeric
                                    WHEN 'COUNT_TRUE' THEN count(*) FILTER (WHERE x.boolean_value IS TRUE)::numeric
                                END AS total
                                """
                        + DEFINITIONS
                        + """
                          LEFT JOIN visible x ON x.statistic_definition_id=d.id
                          WHERE d.sport_id IN (:sports) AND v.aggregation<>'NONE'
                          GROUP BY d.id,d.active,v.name,s.name,v.value_type,v.aggregation,v.unit
                          HAVING d.active OR count(x.statistic_definition_id)>0
                          ORDER BY s.name,v.name,d.id
                          """,
                scope.parameters().addValue("sports", sports),
                (r, n) ->
                        new Aggregate(
                                id(r, "id"),
                                r.getString("name"),
                                r.getString("sport_name"),
                                ValueType.valueOf(r.getString("value_type")),
                                Aggregation.valueOf(r.getString("aggregation")),
                                r.getString("unit"),
                                wire(r.getBigDecimal("total")),
                                r.getString("samples")));
    }

    public Statistics teamTotals(UUID team, List<Aggregate> values) {
        return jdbc.queryForObject(
                """
                SELECT count(*)::text AS played,count(*) FILTER (WHERE own_win)::text AS wins,
                    count(*) FILTER (WHERE own_win IS NULL)::text AS draws,count(*) FILTER (WHERE NOT own_win)::text AS losses,
                    COALESCE(sum(scored),0)::text AS scored,COALESCE(sum(conceded),0)::text AS conceded
                FROM (
                    SELECT CASE WHEN r.home_team_season_id=:id THEN r.home_score ELSE r.away_score END AS scored,
                           CASE WHEN r.home_team_season_id=:id THEN r.away_score ELSE r.home_score END AS conceded,
                           CASE
                             WHEN r.shootout_winner_home IS NOT NULL THEN (r.home_team_season_id=:id)=r.shootout_winner_home
                             WHEN r.home_score<>r.away_score THEN (r.home_team_season_id=:id)=(r.home_score>r.away_score)
                           END AS own_win
                    FROM official_match_results r
                    WHERE r.home_team_season_id=:id OR r.away_team_season_id=:id
                ) official
                """,
                params(team),
                (r, n) ->
                        new Statistics(
                                r.getString("played"),
                                new TeamTotals(
                                        r.getString("wins"),
                                        r.getString("draws"),
                                        r.getString("losses"),
                                        r.getString("scored"),
                                        r.getString("conceded")),
                                values,
                                List.of()));
    }

    private static Specification spec(ResultSet r) throws SQLException {
        return new Specification(
                r.getString("name"),
                ValueType.valueOf(r.getString("value_type")),
                Aggregation.valueOf(r.getString("aggregation")),
                r.getString("unit"),
                wire(r.getBigDecimal("min_value")),
                wire(r.getBigDecimal("max_value")));
    }

    private static UUID id(ResultSet r, String key) throws SQLException {
        return r.getObject(key, UUID.class);
    }

    private static MapSqlParameterSource params(UUID id) {
        return new MapSqlParameterSource("id", id);
    }

    private static BigDecimal decimal(String value) {
        return value == null ? null : new BigDecimal(value);
    }

    private static String wire(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }
}
