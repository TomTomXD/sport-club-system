package cz.jpmad.springprojecttemplate.repository;

import cz.jpmad.springprojecttemplate.api.team.dto.TeamDtos.CoachCandidateResponse;
import cz.jpmad.springprojecttemplate.api.team.dto.TeamDtos.CoachMembershipResponse;
import cz.jpmad.springprojecttemplate.api.team.dto.TeamDtos.Page;
import cz.jpmad.springprojecttemplate.api.team.dto.TeamDtos.PlayerMembershipResponse;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class TeamMembershipRepository {
    private final NamedParameterJdbcTemplate jdbc;
    private final TeamQueries queries;

    private static final String PM =
            "SELECT m.*,p.first_name,p.last_name"
                    + " FROM player_team_memberships m"
                    + " JOIN player_profiles pp ON pp.id=m.player_id"
                    + " JOIN persons p ON p.id=pp.person_id";
    private static final RowMapper<PlayerMembershipResponse> PM_ROW =
            (r, n) ->
                    new PlayerMembershipResponse(
                            r.getObject("id", UUID.class),
                            r.getObject("team_season_id", UUID.class),
                            r.getObject("player_id", UUID.class),
                            r.getString("first_name"),
                            r.getString("last_name"),
                            r.getObject("valid_from", LocalDate.class),
                            r.getObject("valid_to", LocalDate.class));

    private static final String CM =
            "SELECT m.*,u.username,p.first_name,p.last_name"
                    + " FROM coach_team_memberships m"
                    + " JOIN users u ON u.id=m.coach_user_id"
                    + " JOIN persons p ON p.id=u.person_id";
    private static final RowMapper<CoachMembershipResponse> CM_ROW =
            (r, n) ->
                    new CoachMembershipResponse(
                            r.getObject("id", UUID.class),
                            r.getObject("team_season_id", UUID.class),
                            r.getObject("coach_user_id", UUID.class),
                            r.getString("username"),
                            r.getString("first_name"),
                            r.getString("last_name"),
                            r.getObject("valid_from", LocalDate.class),
                            r.getObject("valid_to", LocalDate.class));

    public boolean blocksMembershipChange(
            UUID membershipId,
            UUID team,
            UUID player,
            LocalDate from,
            LocalDate to,
            OffsetDateTime now) {
        return queries.exists(
                """
                SELECT count(*) FROM event_participants ep JOIN events e ON e.id=ep.event_id
                WHERE ep.player_id=:player AND ep.team_season_id=:team AND ep.withdrawn_at IS NULL
                AND e.status='PUBLISHED' AND e.starts_at>:now
                AND NOT (daterange(:from,:to,'[)') @> (e.starts_at AT TIME ZONE 'Europe/Prague')::date)
                AND NOT EXISTS (
                    SELECT 1 FROM player_team_memberships m WHERE m.id<>:membership AND m.player_id=ep.player_id
                    AND m.team_season_id=ep.team_season_id
                    AND daterange(m.valid_from,m.valid_to,'[)') @> (e.starts_at AT TIME ZONE 'Europe/Prague')::date
                )
                """,
                new MapSqlParameterSource()
                        .addValue("membership", membershipId)
                        .addValue("team", team)
                        .addValue("player", player)
                        .addValue("from", from)
                        .addValue("to", to)
                        .addValue("now", now));
    }

    private static final String ACTIVE_ON =
            " WHERE m.team_season_id=:ts AND m.valid_from<=:day AND (m.valid_to IS NULL OR :day<m.valid_to)";
    private static final String PERSON_ORDER = " ORDER BY p.last_name,p.first_name,m.id";

    public List<PlayerMembershipResponse> playersOn(UUID team, LocalDate day) {
        return jdbc.query(PM + ACTIVE_ON + PERSON_ORDER,
                new MapSqlParameterSource().addValue("ts", team).addValue("day", day), PM_ROW);
    }

    public List<CoachMembershipResponse> eligibleCoachesOn(UUID team, LocalDate day) {
        return jdbc.query(CM + ACTIVE_ON + " AND u.id IN (SELECT id FROM (" + CANDIDATES + ") eligible)"
                        + PERSON_ORDER,
                new MapSqlParameterSource().addValue("ts", team).addValue("day", day), CM_ROW);
    }

    public Page<PlayerMembershipResponse> playerMemberships(UUID ts, int page, int size) {
        return queries.page(
                PM + " WHERE m.team_season_id=:ts",
                new MapSqlParameterSource().addValue("ts", ts),
                "m.valid_from,m.id",
                page,
                size,
                PM_ROW);
    }

    public PlayerMembershipResponse playerMembership(UUID id) {
        return queries.one(
                PM + " WHERE m.id=:id", new MapSqlParameterSource().addValue("id", id), PM_ROW);
    }

    public Page<CoachMembershipResponse> coachMemberships(UUID ts, int page, int size) {
        return queries.page(
                CM + " WHERE m.team_season_id=:ts",
                new MapSqlParameterSource().addValue("ts", ts),
                "m.valid_from,m.id",
                page,
                size,
                CM_ROW);
    }

    public CoachMembershipResponse coachMembership(UUID id) {
        return queries.one(
                CM + " WHERE m.id=:id", new MapSqlParameterSource().addValue("id", id), CM_ROW);
    }

    public void insertPlayerMembership(
            UUID id, UUID ts, UUID player, LocalDate from, LocalDate to) {
        jdbc.update(
                "INSERT INTO"
                        + " player_team_memberships(id,team_season_id,player_id,valid_from,valid_to)"
                        + " VALUES(:id,:ts,:member,:f,:t)",
                membershipParams(id, ts, player, from, to));
    }

    public void insertCoachMembership(UUID id, UUID ts, UUID coach, LocalDate from, LocalDate to) {
        jdbc.update(
                "INSERT INTO"
                        + " coach_team_memberships(id,team_season_id,coach_user_id,valid_from,valid_to)"
                        + " VALUES(:id,:ts,:member,:f,:t)",
                membershipParams(id, ts, coach, from, to));
    }

    public void updatePlayerMembership(UUID id, LocalDate from, LocalDate to) {
        jdbc.update(
                "UPDATE player_team_memberships SET valid_from=:f,valid_to=:t WHERE id=:id",
                new MapSqlParameterSource()
                        .addValue("id", id)
                        .addValue("f", from)
                        .addValue("t", to));
    }

    public void updateCoachMembership(UUID id, LocalDate from, LocalDate to) {
        jdbc.update(
                "UPDATE coach_team_memberships SET valid_from=:f,valid_to=:t WHERE id=:id",
                new MapSqlParameterSource()
                        .addValue("id", id)
                        .addValue("f", from)
                        .addValue("t", to));
    }

    private MapSqlParameterSource membershipParams(
            UUID id, UUID ts, UUID member, LocalDate from, LocalDate to) {
        return new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("ts", ts)
                .addValue("member", member)
                .addValue("f", from)
                .addValue("t", to);
    }

    public boolean playerOverlap(UUID ts, UUID member, UUID except, LocalDate from, LocalDate to) {
        return queries.exists(
                "SELECT count(*) FROM player_team_memberships WHERE team_season_id=:ts AND"
                        + " player_id=:member AND id<>:id AND daterange(valid_from,valid_to,'[)') &&"
                        + " daterange(CAST(:f AS date),CAST(:t AS date),'[)')",
                membershipParams(except, ts, member, from, to));
    }

    public boolean coachOverlap(UUID ts, UUID member, UUID except, LocalDate from, LocalDate to) {
        return queries.exists(
                "SELECT count(*) FROM coach_team_memberships WHERE team_season_id=:ts AND"
                        + " coach_user_id=:member AND id<>:id AND daterange(valid_from,valid_to,'[)')"
                        + " && daterange(CAST(:f AS date),CAST(:t AS date),'[)')",
                membershipParams(except, ts, member, from, to));
    }

    private static final String CANDIDATES =
            "SELECT u.id,u.username,p.first_name,p.last_name FROM users u JOIN persons p ON"
                    + " p.id=u.person_id WHERE u.enabled AND u.account_type='STANDARD'";

    public boolean eligibleCoach(UUID id) {
        return queries.exists(
                "SELECT count(*) FROM (" + CANDIDATES + " AND u.id=:id) q",
                new MapSqlParameterSource().addValue("id", id));
    }

    public Page<CoachCandidateResponse> coachCandidates(int page, int size) {
        return queries.page(
                CANDIDATES,
                new MapSqlParameterSource(),
                "p.last_name,p.first_name,u.id",
                page,
                size,
                (r, n) ->
                        new CoachCandidateResponse(
                                r.getObject("id", UUID.class),
                                r.getString("username"),
                                r.getString("first_name"),
                                r.getString("last_name")));
    }
}
