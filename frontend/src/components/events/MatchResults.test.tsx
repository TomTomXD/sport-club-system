import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import MockAdapter from "axios-mock-adapter";
import { afterEach, expect, it, vi } from "vitest";
import { apiClient } from "@/api/api";
import type { MatchDetails } from "@/api/events";
import type { ResultHistory } from "@/api/matchResults";
import { MatchResults } from "./MatchResults";

const match: MatchDetails = {
  competitionSeasonId: null, matchFormatId: "format", homeTeamSeasonId: "home", awayTeamSeasonId: "away",
  homeTeamName: "Domácí", awayTeamName: "Hosté", competitionName: null, formatName: "Fotbal", hasConfirmedResult: false,
};
const history: ResultHistory = {
  matchVersion: "9007199254740993", latestFinalRevisionId: null, canEdit: true, canAnnul: false, requiresCorrectionReason: false,
  format: { scoreMode: "SUM_SCORE", periodLabel: "Poločas", periodsRequired: true, regulationPeriodCount: 2, allowOvertime: false, allowShootout: false },
  draft: null, active: null, history: { items: [], page: 0, size: 20, totalElements: "0", totalPages: 0 },
};
const mock = new MockAdapter(apiClient);
afterEach(() => { cleanup(); mock.reset(); });

it("ukládá části a očekávanou řetězcovou verzi přes skutečný klient s CSRF", async () => {
  mock.onGet("/matches/test/result-revisions").reply(200, history);
  mock.onGet("/auth/csrf").reply(200, { token: "test", headerName: "X-CSRF-TOKEN" });
  mock.onPut("/matches/test/result-revisions/draft").reply(200, history);
  const changed = vi.fn();
  render(<MatchResults id="test" match={match} onChange={changed} />);
  fireEvent.click(await screen.findByRole("button", { name: "Přidat část" }));
  fireEvent.click(screen.getByRole("button", { name: "Přidat část" }));
  screen.getAllByLabelText("Skóre domácích").forEach((input) => fireEvent.change(input, { target: { value: "1" } }));
  screen.getAllByLabelText("Skóre hostů").forEach((input) => fireEvent.change(input, { target: { value: "0" } }));
  fireEvent.click(screen.getByRole("button", { name: "Uložit návrh" }));
  await waitFor(() => expect(changed).toHaveBeenCalledWith("Návrh výsledku uložen."));
  expect(mock.history.put[0].headers?.["X-CSRF-TOKEN"]).toBe("test");
  expect(JSON.parse(mock.history.put[0].data)).toEqual({
    matchVersion: history.matchVersion, supersedesRevisionId: null, correctionReason: null,
    result: {
      decision: "REGULAR", ending: "REGULATION", homeScore: null, awayScore: null, shootoutWinnerHome: null,
      parts: [{ phase: "REGULATION", homeScore: 1, awayScore: 0 }, { phase: "REGULATION", homeScore: 1, awayScore: 0 }],
    },
  });
});

it("ukazuje historii čtenáři bez tlačítek k úpravě", async () => {
  const score = { decision: "REGULAR", ending: "REGULATION", homeScore: 2, awayScore: 0, shootoutWinnerHome: null } as const;
  mock.onGet("/matches/test/result-revisions").reply(200, {
    ...history, matchVersion: null, format: null, canEdit: false,
    active: { id: "first", revision: 1, status: "CONFIRMED", score, parts: [] },
  });
  render(<MatchResults id="test" match={match} onChange={vi.fn()} />);
  expect(await screen.findByText("2 : 0")).toBeInTheDocument();
  expect(screen.queryByText("Připravit opravu výsledku")).not.toBeInTheDocument();
  expect(screen.queryByText("Anulovat výsledek")).not.toBeInTheDocument();
});

it("odesílá individuální celé číslo jako přesný řetězec s verzí definice", async () => {
  mock.onGet("/matches/test/result-revisions").reply(200, {
    ...history,
    format: { ...history.format, periodsRequired: false },
    statisticOptions: {
      players: [
        { id: "player", name: "Testovací hráč" }, { id: "second", name: "Druhý hráč" },
        { id: "third", name: "Třetí hráč" },
      ],
      definitions: [{
        id: "definition", current: { id: "definition-version", specification: { name: "Testovací výkon", valueType: "INTEGER", unit: null } },
      }],
    },
  });
  mock.onGet("/auth/csrf").reply(200, { token: "test", headerName: "X-CSRF-TOKEN" });
  mock.onPut("/matches/test/result-revisions/draft").reply(200, history);
  const changed = vi.fn();
  render(<MatchResults id="test" match={match} onChange={changed} />);
  fireEvent.change(await screen.findByLabelText("Testovací hráč · Testovací výkon"), { target: { value: "9007199254740993" } });
  fireEvent.change(screen.getByLabelText("Druhý hráč · Testovací výkon"), { target: { value: "0" } });
  const cleared = screen.getByLabelText("Třetí hráč · Testovací výkon");
  fireEvent.change(cleared, { target: { value: "5" } });
  fireEvent.change(cleared, { target: { value: "" } });
  fireEvent.click(screen.getByRole("checkbox", { name: "Testovací výkon" }));
  expect(screen.queryByLabelText("Druhý hráč · Testovací výkon")).not.toBeInTheDocument();
  fireEvent.change(screen.getByLabelText("Konečné skóre domácích"), { target: { value: "1" } });
  fireEvent.change(screen.getByLabelText("Konečné skóre hostů"), { target: { value: "0" } });
  fireEvent.click(screen.getByRole("button", { name: "Uložit návrh" }));
  await waitFor(() => expect(changed).toHaveBeenCalledWith("Návrh výsledku uložen."));
  expect(JSON.parse(mock.history.put[0].data).statistics).toEqual([{
    playerId: "player", statisticDefinitionId: "definition", statisticDefinitionVersionId: "definition-version",
    integerValue: "9007199254740993", decimalValue: null, booleanValue: null, textValue: null,
  }, {
    playerId: "second", statisticDefinitionId: "definition", statisticDefinitionVersionId: "definition-version",
    integerValue: "0", decimalValue: null, booleanValue: null, textValue: null,
  }]);
});

it("vyžaduje důvod i pro první výsledek v archivované sezóně", async () => {
  mock.onGet("/matches/test/result-revisions").reply(200, { ...history, requiresCorrectionReason: true });
  render(<MatchResults id="test" match={match} onChange={vi.fn()} />);
  expect(await screen.findByRole("textbox", { name: "Důvod (povinný)" })).toBeRequired();
});
