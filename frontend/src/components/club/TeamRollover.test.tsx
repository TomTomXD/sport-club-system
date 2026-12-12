import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import MockAdapter from "axios-mock-adapter";
import { afterEach, expect, it } from "vitest";
import { apiClient } from "@/api/api";
import { TeamRollover } from "./TeamRollover";

const mock = new MockAdapter(apiClient);
afterEach(() => { cleanup(); mock.reset(); });

it("přenese jen označené členy a nabídne odkaz na nový tým", async () => {
  const team = {
    id: "source", teamId: "team", seasonId: "original", sportId: "sport", sportName: "Fotbal",
    teamName: "A", displayName: "Áčko", isClubTeam: true, seasonName: "Původní sezóna",
    startsOn: "2026-07-01", endsOn: "2027-07-01", archived: true,
  };
  mock.onGet("/team-seasons/source/rollover-options").reply(200, {
    sourceOn: "2027-06-30",
    players: [
      { playerId: "selected", firstName: "Jan", lastName: "Pokračuje" },
      { playerId: "other", firstName: "Petr", lastName: "Zůstává" },
    ],
    coaches: [{ coachUserId: "coach", firstName: "Eva", lastName: "Trenérka", username: "eva" }],
  });
  mock.onGet("/seasons").reply(200, { totalPages: 1, items: [
    { id: "original", name: "Původní sezóna", startsOn: "2026-07-01", archived: true },
    { id: "next", name: "Další sezóna", startsOn: "2027-07-01", archived: false },
  ] });
  mock.onGet("/auth/csrf").reply(200, { token: "test", headerName: "X-CSRF-TOKEN" });
  mock.onPost("/team-seasons/source/rollover").reply(201, { ...team, id: "created" });

  render(<TeamRollover team={team} />);
  fireEvent.click(screen.getByRole("button", { name: "Připravit tým na další sezónu" }));
  fireEvent.change(await screen.findByLabelText("Cílová sezóna"), { target: { value: "next" } });
  fireEvent.click(screen.getByRole("checkbox", { name: "Jan Pokračuje" }));
  fireEvent.click(screen.getByRole("checkbox", { name: "Eva Trenérka (eva)" }));
  fireEvent.click(screen.getByRole("button", { name: "Vytvořit tým v nové sezóně" }));
  expect(await screen.findByRole("link", { name: "Otevřít novou soupisku" }))
    .toHaveAttribute("href", "/admin/teams/created");
  expect(JSON.parse(mock.history.post[0].data)).toEqual({
    seasonId: "next", sourceOn: "2027-06-30", displayName: "Áčko",
    playerIds: ["selected"], coachUserIds: ["coach"],
  });
});
