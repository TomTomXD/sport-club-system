-- Check existing rows and the final state of transactions that change either representation.
CREATE FUNCTION p18_assert_match_event_teams(target_event uuid) RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM matches m
        WHERE m.event_id=target_event AND (
            EXISTS (
                SELECT ts.id
                FROM team_seasons ts JOIN teams t ON t.id=ts.team_id
                WHERE ts.id IN (m.home_team_season_id,m.away_team_season_id) AND t.is_club_team
                EXCEPT
                SELECT et.team_season_id FROM event_teams et WHERE et.event_id=m.event_id
            )
            OR EXISTS (
                SELECT et.team_season_id FROM event_teams et WHERE et.event_id=m.event_id
                EXCEPT
                SELECT ts.id
                FROM team_seasons ts JOIN teams t ON t.id=ts.team_id
                WHERE ts.id IN (m.home_team_season_id,m.away_team_season_id) AND t.is_club_team
            )
        )
    ) THEN
        RAISE EXCEPTION 'Event teams do not match the club sides of match %', target_event
            USING ERRCODE='23514', CONSTRAINT='match_event_teams_exact';
    END IF;
END $$;

DO $$
DECLARE target_event uuid;
BEGIN
    -- Keep writes out until the existing-data check and installation of both triggers complete.
    LOCK TABLE event_teams, matches IN SHARE ROW EXCLUSIVE MODE;
    FOR target_event IN SELECT event_id FROM matches LOOP
        PERFORM p18_assert_match_event_teams(target_event);
    END LOOP;
END $$;

CREATE FUNCTION p18_guard_match_event_teams() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    old_event uuid;
    new_event uuid;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        old_event := OLD.event_id;
    END IF;
    IF TG_OP <> 'DELETE' THEN
        new_event := NEW.event_id;
    END IF;

    -- Serialize checks on the same event, even when the match row did not yet exist.
    PERFORM id FROM events WHERE id IN (old_event,new_event) ORDER BY id FOR NO KEY UPDATE;
    IF old_event IS NOT NULL THEN
        PERFORM p18_assert_match_event_teams(old_event);
    END IF;
    IF new_event IS NOT NULL AND new_event IS DISTINCT FROM old_event THEN
        PERFORM p18_assert_match_event_teams(new_event);
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER match_event_teams_exact
AFTER INSERT OR UPDATE OR DELETE ON event_teams
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION p18_guard_match_event_teams();

CREATE CONSTRAINT TRIGGER match_sides_event_teams_exact
AFTER INSERT OR UPDATE OF event_id,home_team_season_id,away_team_season_id ON matches
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION p18_guard_match_event_teams();
