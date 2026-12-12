-- The current official result is shared by standings and both kinds of statistics.
CREATE VIEW official_match_results AS
SELECT m.event_id,
       e.season_id,
       m.competition_season_id,
       m.home_team_season_id,
       m.away_team_season_id,
       r.id AS result_revision_id,
       r.decision,
       r.ending,
       r.home_score,
       r.away_score,
       r.shootout_winner_home
FROM matches m
JOIN events e ON e.id=m.event_id
JOIN match_result_revisions r ON r.id=m.active_result_revision_id AND r.event_id=m.event_id
WHERE e.status='COMPLETED' AND r.status='CONFIRMED';
