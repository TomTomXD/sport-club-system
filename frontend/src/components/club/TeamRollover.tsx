"use client";

import Link from "next/link";
import { useCallback, useState, type FormEvent } from "react";
import { allPages, getRolloverOptions, getSeasons, rolloverTeam, type TeamSeasonResponse } from "@/api/teams";
import { FormError } from "./Fields";
import { ResourceView, useResource } from "./Resource";

export function TeamRollover({ team }: { team: TeamSeasonResponse }) {
  const [open, setOpen] = useState(false);
  return <section className="detail-card">
    <button type="button" className="text-button" aria-expanded={open} onClick={() => setOpen(!open)}>
      Připravit tým na další sezónu
    </button>
    {open && <RolloverForm team={team} />}
  </section>;
}

function RolloverForm({ team }: { team: TeamSeasonResponse }) {
  const [saved, setSaved] = useState<TeamSeasonResponse | null>(null);
  const [failure, setFailure] = useState<unknown>(null);
  const [pending, setPending] = useState(false);
  const load = useCallback(async () => {
    const [candidates, seasons] = await Promise.all([getRolloverOptions(team.id), allPages(getSeasons)]);
    return { candidates, targets: seasons.filter((season) => !season.archived && season.startsOn >= team.endsOn) };
  }, [team.id, team.endsOn]);
  const options = useResource(load, team.id);
  if (saved) return <p role="status">Tým byl vytvořen. <Link href={`/admin/teams/${saved.id}`}>Otevřít novou soupisku</Link></p>;
  return <ResourceView {...options}>{({ candidates, targets }) => {
    async function submit(event: FormEvent<HTMLFormElement>) {
      event.preventDefault();
      if (pending) return;
      const fields = new FormData(event.currentTarget);
      setFailure(null);
      setPending(true);
      try {
        setSaved(await rolloverTeam(team.id, {
          sourceOn: candidates.sourceOn,
          seasonId: String(fields.get("seasonId")),
          displayName: String(fields.get("displayName")).trim(),
          playerIds: fields.getAll("players").map(String),
          coachUserIds: fields.getAll("coaches").map(String),
        }));
      } catch (error) {
        setFailure(error);
      } finally {
        setPending(false);
      }
    }

    return <form className="club-form" onSubmit={submit} aria-busy={pending}>
      <fieldset disabled={pending}>
        <p>Zdrojová soupiska ke dni {candidates.sourceOn}.</p>
        {targets.length ? <label className="field">Cílová sezóna
          <select name="seasonId" required defaultValue=""><option value="">Vyberte sezónu</option>
            {targets.map((season) => <option key={season.id} value={season.id}>{season.name}</option>)}
          </select>
        </label> : <p>Nejprve založte navazující sezónu.</p>}
        <label className="field">Název týmu v nové sezóně
          <input name="displayName" required maxLength={120} defaultValue={team.displayName} />
        </label>
        <fieldset className="event-team-picker"><legend>Hráči</legend>
          {candidates.players.map((player) => <label key={player.playerId} className="checkbox-field">
            <input type="checkbox" name="players" value={player.playerId} />{player.firstName} {player.lastName}
          </label>)}
          {!candidates.players.length && <p>K tomuto dni nemá tým žádné hráče.</p>}
        </fieldset>
        <fieldset className="event-team-picker"><legend>Trenéři</legend>
          {candidates.coaches.map((coach) => <label key={coach.coachUserId} className="checkbox-field">
            <input type="checkbox" name="coaches" value={coach.coachUserId} />{coach.firstName} {coach.lastName} ({coach.username})
          </label>)}
          {!candidates.coaches.length && <p>K tomuto dni nemá tým žádné dostupné trenéry.</p>}
        </fieldset>
        <FormError error={failure} />
        <button type="submit" className="button" disabled={!targets.length}>Vytvořit tým v nové sezóně</button>
      </fieldset>
    </form>;
  }}</ResourceView>;
}
