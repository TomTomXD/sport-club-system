import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import { editEvent, getEvent, getParticipantSideChoices, publishMatch, type EventDetails } from "@/api/events";
import { EventDetail } from "./EventDetail";
import { EventForm } from "./EventForm";

vi.mock("next/navigation", () => ({ useRouter: () => ({}) }));
vi.mock("@/context/AuthContext", () => ({ useAuth: () => ({ user: { id: "admin", role: "ADMIN" } }) }));
vi.mock("@/api/events", async (importOriginal) => ({
  ...await importOriginal<typeof import("@/api/events")>(),
  editEvent: vi.fn(), getEvent: vi.fn(), getParticipantSideChoices: vi.fn(), publishMatch: vi.fn(),
}));

it("při zveřejnění odešle tým vybraný pro hráče se dvěma členstvími", async () => {
  const startsAt = new Date(Date.now() + 86_400_000).toISOString();
  const endsAt = new Date(Date.now() + 90_000_000).toISOString();
  const team = { seasonId: "season", sportId: "sport", clubTeam: true };
  const draft: EventDetails = {
    event: {
      id: "event", version: "0", seasonId: "season", type: "MATCH", status: "DRAFT",
      nominationPublishedAt: null, canManage: true,
      schedule: { title: "Trénink", startsAt, endsAt, description: null, location: null, availabilityDeadline: null },
    },
    teams: [{ ...team, id: "home", name: "Domácí" }, { ...team, id: "away", name: "Hosté" }],
    match: null, participants: [],
  };
  vi.mocked(getEvent).mockResolvedValue(draft);
  vi.mocked(getParticipantSideChoices).mockResolvedValue([
    { playerId: "player", name: "Hráč", teamSeasonIds: ["home", "away"] },
  ]);
  vi.mocked(publishMatch).mockResolvedValue(draft);
  render(<EventDetail id="event" />);
  fireEvent.change(await screen.findByLabelText("Tým pro Hráč"), { target: { value: "away" } });
  fireEvent.click(screen.getByRole("button", { name: "Zveřejnit akci" }));
  await waitFor(() => expect(publishMatch).toHaveBeenCalledExactlyOnceWith(
    "event", "0", [{ playerId: "player", teamSeasonId: "away" }],
  ));
});


it("změní stranu konceptu a u soutěže ponechá odvození formátu serveru", async () => {
  const startsAt = "2026-10-28T15:00:00Z";
  const endsAt = "2026-10-28T16:00:00Z";
  const schedule = { title: "Zápas", startsAt, endsAt, description: null, location: null, availabilityDeadline: null };
  const draft = { id: "event", version: "3", seasonId: "season", type: "MATCH", status: "DRAFT",
    nominationPublishedAt: null, canManage: true, schedule } as const;
  const match = { competitionSeasonId: null, matchFormatId: "format",
    homeTeamSeasonId: "home", awayTeamSeasonId: "away" };
  render(<EventForm event={draft} draftMatch={match} options={{
    seasons: [{ id: "season", name: "Sezóna", startsOn: "2026-09-01", endsOn: "2027-07-01" }],
    teams: [
      { id: "home", name: "Domácí", seasonId: "season", sportId: "sport", clubTeam: true },
      { id: "away", name: "Stávající hosté", seasonId: "season", sportId: "sport", clubTeam: false },
      { id: "new", name: "Noví hosté", seasonId: "season", sportId: "sport", clubTeam: false },
    ],
    formats: [{ id: "format", name: "Formát", sportId: "sport" }],
    competitions: [{ id: "league", name: "Liga", teamSeasonIds: ["home", "new"], matchFormatId: "format" }],
  }} />);
  expect(screen.getByLabelText("Hostující tým")).toHaveValue("away");
  fireEvent.change(screen.getByLabelText("Hostující tým"), { target: { value: "new" } });
  fireEvent.change(screen.getByLabelText("Soutěžní ročník"), { target: { value: "league" } });
  fireEvent.click(screen.getByRole("button", { name: "Uložit změny" }));
  await waitFor(() => expect(editEvent).toHaveBeenCalledWith(
    "event", "3", schedule, { homeTeamSeasonId: "home", awayTeamSeasonId: "new", competitionSeasonId: "league" },
  ));
});
