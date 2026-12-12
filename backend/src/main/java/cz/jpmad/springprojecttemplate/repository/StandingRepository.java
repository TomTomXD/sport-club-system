package cz.jpmad.springprojecttemplate.repository;

import cz.jpmad.springprojecttemplate.api.competition.dto.StandingDtos.OfficialMatch;
import cz.jpmad.springprojecttemplate.api.competition.dto.StandingDtos.TieDecision;
import cz.jpmad.springprojecttemplate.api.event.EventDtos.Page;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

@Repository
@RequiredArgsConstructor
public class StandingRepository {
    private final NamedParameterJdbcTemplate jdbc;

    private static final String DECISIONS =
            """
            SELECT d.*,ARRAY(
                SELECT e.team_season_id::text FROM competition_tie_decision_entries e
                WHERE e.decision_id=d.id ORDER BY e.position
            ) AS teams FROM competition_tie_decisions d WHERE d.competition_season_id=:season
            """;
    private static final RowMapper<TieDecision> DECISION =
            (r, n) ->
                    new TieDecision(
                            r.getObject("id", UUID.class),
                            r.getString("results_revision"),
                            r.getObject("supersedes_decision_id", UUID.class),
                            r.getString("reason"),
                            r.getObject("decided_at", OffsetDateTime.class),
                            Arrays.stream((String[]) r.getArray("teams").getArray())
                                    .map(UUID::fromString)
                                    .toList());

    public List<OfficialMatch> officialMatches(UUID id) {
        return jdbc.query(
                """
                SELECT r.home_team_season_id,r.away_team_season_id,r.decision,r.ending,r.home_score,r.away_score,
                       r.shootout_winner_home,p.part_home,p.part_away
                FROM official_match_results r
                LEFT JOIN LATERAL (
                    SELECT COALESCE(sum(home_score),0) AS part_home,COALESCE(sum(away_score),0) AS part_away
                    FROM match_periods WHERE result_revision_id=r.result_revision_id AND phase<>'SHOOTOUT'
                ) p ON TRUE
                WHERE r.competition_season_id=:season
                """,
                season(id),
                (r, n) ->
                        new OfficialMatch(
                                r.getObject("home_team_season_id", UUID.class),
                                r.getObject("away_team_season_id", UUID.class),
                                MatchResultRepository.readScore(r),
                                r.getLong("part_home"),
                                r.getLong("part_away")));
    }

    public List<TieDecision> activeDecisions(UUID id, String version) {
        return jdbc.query(
                DECISIONS
                        + """
                                AND d.results_revision=:version AND NOT EXISTS (
                                    SELECT 1 FROM competition_tie_decisions later WHERE later.supersedes_decision_id=d.id
                                )
                                """,
                season(id).addValue("version", Long.parseLong(version)),
                DECISION);
    }

    public Page<TieDecision> history(UUID id, int page, int size) {
        var args = season(id);
        long count =
                jdbc.queryForObject(
                        "SELECT count(*) FROM competition_tie_decisions WHERE"
                            + " competition_season_id=:season",
                        args,
                        Long.class);
        var decisions =
                jdbc.query(
                        DECISIONS + " ORDER BY d.decided_at DESC,d.id LIMIT :size OFFSET :offset",
                        args.addValue("size", size).addValue("offset", (long) page * size),
                        DECISION);
        return new Page<>(decisions, page, size, count);
    }

    public void insert(UUID id, TieDecision decision, UUID actor) {
        jdbc.update(
                """
                INSERT INTO competition_tie_decisions(id,competition_season_id,results_revision,supersedes_decision_id,
                    reason,decided_by,decided_at)
                VALUES(:id,:season,:version,:supersedes,:reason,:actor,:now)
                """,
                season(id)
                        .addValue("id", decision.id())
                        .addValue("version", Long.parseLong(decision.resultsRevision()))
                        .addValue("supersedes", decision.supersedesDecisionId())
                        .addValue("reason", decision.reason())
                        .addValue("actor", actor)
                        .addValue("now", decision.decidedAt()));
        jdbc.batchUpdate(
                """
                INSERT INTO competition_tie_decision_entries(decision_id,competition_season_id,team_season_id,position)
                VALUES(:decision,:season,:team,:position)
                """,
                IntStream.range(0, decision.teamSeasonIds().size())
                        .mapToObj(
                                i ->
                                        season(id)
                                                .addValue("decision", decision.id())
                                                .addValue("team", decision.teamSeasonIds().get(i))
                                                .addValue("position", i + 1))
                        .toArray(MapSqlParameterSource[]::new));
    }

    private static MapSqlParameterSource season(UUID id) {
        return new MapSqlParameterSource("season", id);
    }
}
