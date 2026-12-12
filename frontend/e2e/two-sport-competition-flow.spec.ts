import { randomUUID } from "node:crypto";
import { expect, test, type APIRequestContext } from "@playwright/test";
import { clubDateKey } from "../src/components/events/clubTime";

const apiUrl = process.env.E2E_API_URL ?? "http://localhost:8080/api";

function client(context: APIRequestContext) {
  return async <T>(method: "GET" | "POST" | "PUT", path: string, data?: object, status = 200): Promise<T> => {
    let headers: Record<string, string> | undefined;
    if (method !== "GET") {
      const csrf = await context.get(apiUrl + "/auth/csrf");
      expect(csrf.ok()).toBe(true);
      const token = await csrf.json();
      headers = { [token.headerName]: token.token };
    }
    const response = await context.fetch(apiUrl + path, { method, data, headers });
    expect(response.status(), `${method} ${path}: ${await response.text()}`).toBe(status);
    return response.json();
  };
}

type Id = { id: string };
type Result = { matchVersion: string; draft: Id; active: Id; history: { items: Id[] } };
type Standings = { resultsRevision: string; rows: { teamSeasonId: string; played: number; points: string; scoreFor: string }[] };
type Statistics = { played: string; values: { definitionId: string; value: string; sampleCount: string }[] };
const sports = [
  { code: "FOOTBALL", name: "Fotbal", part: "Poločas", initial: [[1, 1], [1, 0]], corrected: [[1, 1], [0, 0]],
    win: 3, loss: 0, forfeit: 3, pointsAfter: "1", stat: "Góly", before: "2", after: "1", overtime: false },
  { code: "BASKETBALL", name: "Basketbal", part: "Čtvrtina",
    initial: [[10, 10], [10, 10], [10, 10], [10, 10], [4, 2]],
    corrected: [[10, 10], [10, 10], [10, 10], [10, 10], [2, 4]],
    win: 2, loss: 1, forfeit: 20, pointsAfter: "1", stat: "Body hráče", before: "18", after: "19", overtime: true },
];

test("fotbal a basketbal v jednom klubu od soupisky po opravenou archivovanou sezónu", async ({ page, browser }, testInfo) => {
  const token = process.env.E2E_SETUP_TOKEN;
  test.skip(!token || testInfo.project.name !== (process.env.E2E_SETUP_PROJECT ?? "desktop"),
    "Vyžaduje vlastní čistou databázi, instalační token a jeden projekt Playwright.");
  test.setTimeout(150_000);

  const admin = client(page.request);
  const coachContext = await browser.newContext();
  const playerContext = await browser.newContext();
  try {
    const coach = client(coachContext.request);
    const player = client(playerContext.request);
    async function register(api: ReturnType<typeof client>, name: string) {
      const credentials = { username: name.toLowerCase() + "-" + randomUUID(), password: randomUUID() };
      await api("POST", "/auth/register", credentials, 201);
      await api("POST", "/auth/login", credentials);
      return api<Id>("POST", "/me/person", { firstName: name, lastName: "Test", birthDate: "2000-01-01" }, 201);
    }
    await register(admin, "Správce");
    await admin("POST", "/club/setup", { token });
    await register(coach, "Trenér");
    const coachUser = await coach<Id>("GET", "/auth/me");
    const person = await register(player, "Hráč");
    const profile = await admin<Id>("POST", "/players", { personId: person.id }, 201);
    const startsOn = clubDateKey(new Date(Date.now() - 86_400_000));
    const endsOn = clubDateKey(new Date(Date.now() + 3 * 86_400_000));
    const season = await admin<Id>("POST", "/seasons", { name: "Společná sezóna", startsOn, endsOn }, 201);

    async function prepare(settings: (typeof sports)[number]) {
      const sport = await admin<Id>("POST", "/sports", { code: settings.code, name: settings.name }, 201);
      const createTeam = async (label: string, isClubTeam: boolean) => {
        const name = `${settings.name} ${label}`;
        const team = await admin<Id>("POST", "/teams", { sportId: sport.id, name, isClubTeam }, 201);
        return admin<Id>("POST", "/team-seasons", { teamId: team.id, seasonId: season.id, displayName: name }, 201);
      };
      const home = await createTeam("klub", true);
      const away = await createTeam("soupeř", false);
      await admin("POST", `/team-seasons/${home.id}/player-memberships`, { playerId: profile.id, validFrom: startsOn, validTo: null }, 201);
      await admin("POST", `/team-seasons/${home.id}/coach-memberships`, { coachUserId: coachUser.id, validFrom: startsOn, validTo: null }, 201);
      const format = await admin<Id>("POST", "/match-formats", { sportId: sport.id, name: settings.part, configuration: {
        scoreMode: "SUM_SCORE", allowDraw: !settings.overtime, periodsRequired: true, periodLabel: settings.part,
        regulationPeriodCount: settings.overtime ? 4 : 2, winsRequired: null, allowOvertime: settings.overtime,
        allowShootout: false, shootoutWinnerBonus: 0, friendlyForfeitLoserScore: 0, friendlyForfeitWinnerScore: settings.forfeit,
      } }, 201);
      const competition = await admin<Id>("POST", "/competitions", { sportId: sport.id, name: settings.name + " liga" }, 201);
      const pointRules = [{ outcome: "WIN", ending: "REGULATION", points: settings.win },
        { outcome: "LOSS", ending: "REGULATION", points: settings.loss }];
      if (settings.overtime) {
        pointRules.push({ outcome: "WIN", ending: "OVERTIME", points: settings.win },
          { outcome: "LOSS", ending: "OVERTIME", points: settings.loss });
      } else {
        pointRules.push({ outcome: "DRAW", ending: "REGULATION", points: 1 });
      }
      const round = await admin<{ season: Id & { version: string } }>("POST", "/competition-seasons", {
        competitionId: competition.id, seasonId: season.id, matchFormatId: format.id,
        configuration: {
          headToHeadMissingPolicy: settings.overtime ? "PLAYED_ONLY" : "REQUIRE_COMPLETE",
          headToHeadMeetingsPerPair: 1, restartHeadToHeadOnSubgroup: false, pointRules,
          rankingCriteria: [{ priority: 1, metric: "POINTS", direction: "DESC" }],
          forfeitRules: [
            { decision: "FORFEIT_HOME", homeScore: 0, awayScore: settings.forfeit, homePoints: 0, awayPoints: settings.win },
            { decision: "FORFEIT_AWAY", homeScore: settings.forfeit, awayScore: 0, homePoints: settings.win, awayPoints: 0 },
          ],
        },
      }, 201);
      const id = round.season.id;
      const joined = await admin<{ version: string }>("POST", `/competition-seasons/${id}/entries`,
        { version: round.season.version, teamSeasonId: home.id });
      await admin("POST", `/competition-seasons/${id}/entries`, { version: joined.version, teamSeasonId: away.id });
      const definition = await admin<Id & { current: Id }>("POST", "/statistic-definitions", {
        sportId: sport.id, specification: { name: settings.stat, valueType: "INTEGER", aggregation: "SUM", minValue: "0" },
      }, 201);
      return { settings, home, away, id, definition };
    }

    const rounds = [];
    for (const sport of sports) rounds.push(await prepare(sport));
    const start = Date.now() + 25_000;
    const end = start + 1_000;
    const matches = [];
    for (const round of rounds) {
      const { event } = await coach<{ event: Id & { version: string } }>("POST", "/events", {
        type: "MATCH", seasonId: season.id, schedule: {
          title: round.settings.name + " soutěžní zápas",
          startsAt: new Date(start).toISOString(), endsAt: new Date(end).toISOString(),
        },
        match: { competitionSeasonId: round.id, homeTeamSeasonId: round.home.id, awayTeamSeasonId: round.away.id },
      }, 201);
      const path = `/events/${event.id}`;
      const published = await coach<{ event: { version: string } }>("POST", path + "/publish", { version: event.version });
      const participant = path + `/participants/${profile.id}`;
      await player("PUT", participant + "/availability", { version: "0", availability: "AVAILABLE" });
      const nominated = await coach<{ event: { version: string } }>("PUT", path + "/nomination", {
        version: published.event.version, entries: [{ playerId: profile.id, version: "1", nomination: "SELECTED" }],
      });
      await coach("POST", path + "/nomination/publish", { version: nominated.event.version });
      const selected = await player<{ participants: { nomination: string }[] }>("GET", path);
      expect(selected.participants.map((entry) => entry.nomination)).toEqual(["SELECTED"]);
      matches.push({ ...round, event, participant });
    }

    await expect.poll(() => Date.now(), { timeout: 40_000 }).toBeGreaterThan(end);
    for (const match of matches) {
      await coach("PUT", match.participant + "/attendance", { version: "3", attendance: "PRESENT", played: true });
      const path = `/matches/${match.event.id}/result-revisions`;
      const standingPath = `/competition-seasons/${match.id}/standings`;
      const statisticsPath = `/players/${profile.id}/statistics?seasonId=${season.id}`;
      const teamStatisticsPath = `/team-seasons/${match.home.id}/statistics`;
      const assertOfficial = async (revision: string, points: string, stat: string, scoreFor: string) => {
        const standings = await player<Standings>("GET", standingPath);
        expect(standings.resultsRevision).toBe(revision);
        expect(standings.rows.find((row) => row.teamSeasonId === match.home.id))
          .toMatchObject({ played: 1, points, scoreFor });
        for (const path of [statisticsPath, teamStatisticsPath]) {
          const statistics = await player<Statistics>("GET", path);
          expect(statistics.values.find((entry) => entry.definitionId === match.definition.id))
            .toMatchObject({ value: stat, sampleCount: "1" });
        }
      };
      const confirm = async (base: Id | null, version: string, parts: number[][], stat: string) => {
        const draft = await coach<Result>("PUT", path + "/draft", {
          matchVersion: version, supersedesRevisionId: base?.id ?? null,
          correctionReason: base ? "Oprava zápisu po kontrole" : null,
          result: {
            decision: "REGULAR", ending: match.settings.overtime ? "OVERTIME" : "REGULATION",
            parts: parts.map(([homeScore, awayScore], index) => ({
              phase: index === 4 ? "OVERTIME" : "REGULATION", homeScore, awayScore,
            })),
          },
          statistics: [{
            playerId: profile.id, statisticDefinitionId: match.definition.id,
            statisticDefinitionVersionId: match.definition.current.id, integerValue: stat,
          }],
        });
        return coach<Result>("POST", path + `/${draft.draft.id}/confirm`, { matchVersion: draft.matchVersion });
      };
      const first = await confirm(null, "0", match.settings.initial, match.settings.before);
      await assertOfficial("1", String(match.settings.win), match.settings.before, match.settings.overtime ? "44" : "2");
      const corrected = await confirm(first.active, first.matchVersion, match.settings.corrected, match.settings.after);
      await assertOfficial("2", match.settings.pointsAfter, match.settings.after, match.settings.overtime ? "42" : "1");
      expect(corrected.history.items.map(({ id }) => id)).toContain(first.active.id);
    }

    await admin("POST", `/seasons/${season.id}/archive`, {});
    for (const { id, settings } of matches) {
      await page.goto(`/competitions/${id}`);
      await expect(page.getByRole("heading", { name: "Tabulka soutěže" })).toBeVisible();
      await expect(page.getByRole("row").filter({ hasText: settings.name + " klub" })).toBeVisible();
    }
    await page.goto(`/players/${profile.id}`);
    for (const { settings } of matches) {
      await expect(page.getByText(`${settings.name} · ${settings.stat} · Součet: ${settings.after} (1 hodnot)`)).toBeVisible();
    }
  } finally {
    await coachContext.close();
    await playerContext.close();
  }
});
