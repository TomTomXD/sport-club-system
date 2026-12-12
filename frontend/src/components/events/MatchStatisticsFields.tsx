"use client";

import { useState } from "react";
import type { RecordedStatistic, StatisticInput, StatisticOptions } from "@/api/statistics";

function ValueField({ row, label, change }: {
  row: RecordedStatistic; label: string; change: (change: Partial<StatisticInput>) => void;
}) {
  switch (row.valueType) {
    case "BOOLEAN": return <select aria-label={label} value={row.value.booleanValue === null ? "" : String(row.value.booleanValue)}
      onChange={(event) => change({ booleanValue: event.target.value === "" ? null : event.target.value === "true" })}>
      <option value="">Bez hodnoty</option><option value="true">Ano</option><option value="false">Ne</option>
    </select>;
    case "TEXT": return <input aria-label={label} maxLength={1000} value={row.value.textValue ?? ""}
      onChange={(event) => change({ textValue: event.target.value || null })} />;
    case "INTEGER": return <input aria-label={label} inputMode="numeric" maxLength={20} value={row.value.integerValue ?? ""}
      onChange={(event) => change({ integerValue: event.target.value || null })} />;
    case "DECIMAL": return <input aria-label={label} inputMode="decimal" maxLength={22} value={row.value.decimalValue ?? ""}
      onChange={(event) => change({ decimalValue: event.target.value || null })} />;
  }
}

export function MatchStatisticsFields({ options, values, change }: {
  options: StatisticOptions; values: RecordedStatistic[]; change: (values: RecordedStatistic[]) => void;
}) {
  const [selected, setSelected] = useState(() => new Set(
    values.length ? values.map(({ value }) => value.statisticDefinitionId) : options.definitions.slice(0, 1).map(({ id }) => id),
  ));
  const eligible = new Map(options.players.map(({ id, name }) => [id, name]));
  const players = new Map(eligible);
  const definitions = new Map(options.definitions.map((definition) => [definition.id, definition]));
  const columns = new Map<string, Pick<RecordedStatistic, "name" | "valueType" | "unit">>(
    options.definitions.map(({ id, current }) => [id, current.specification]),
  );
  const cells = new Map(values.map((row) => [cellKey(row.value.playerId, row.value.statisticDefinitionId), row]));
  for (const row of values) {
    if (!players.has(row.value.playerId)) players.set(row.value.playerId, row.playerName);
    if (!columns.has(row.value.statisticDefinitionId)) {
      columns.set(row.value.statisticDefinitionId, {
        name: row.name, valueType: row.valueType, unit: row.unit,
      });
    }
  }

  if (!columns.size) return null;
  const visible = [...columns].filter(([id]) => selected.has(id));
  function update(row: RecordedStatistic, patch: Partial<StatisticInput>) {
    const value = { ...row.value, ...patch };
    const next = values.filter(({ value: old }) => cellKey(old.playerId, old.statisticDefinitionId) !== cellKey(value.playerId, value.statisticDefinitionId));
    if (value.integerValue !== null || value.decimalValue !== null || value.booleanValue !== null || value.textValue !== null) {
      next.push({ ...row, value });
    }
    change(next);
  }
  return <fieldset className="detail-card">
    <legend>Statistiky hráčů</legend>
    {players.size === 0 ? <p>Pro zápis statistiky nejprve zaznamenejte docházku a nastoupení.</p> : <>
      <fieldset className="event-team-picker"><legend>Zobrazené statistiky</legend>
        {[...columns].map(([id, spec]) => <label key={id} className="checkbox-field">
          <input type="checkbox" checked={selected.has(id)} onChange={(event) => {
            const next = new Set(selected);
            if (event.target.checked) next.add(id); else next.delete(id);
            setSelected(next);
          }} />{spec.name}
        </label>)}
      </fieldset>
      {!!visible.length && <div className="standings-scroll" role="region" aria-label="Tabulka statistik hráčů" tabIndex={0}>
        <table className="match-statistics-grid">
          <thead><tr><th scope="col">Hráč</th>{visible.map(([id, spec]) =>
            <th scope="col" key={id}>{spec.name}{spec.unit ? ` (${spec.unit})` : ""}</th>)}</tr></thead>
          <tbody>{[...players].map(([playerId, name]) => <tr key={playerId}>
            <th scope="row">{name}</th>
            {visible.map(([id, spec]) => {
              const definition = definitions.get(id);
              const row = cells.get(cellKey(playerId, id)) ?? (definition && eligible.has(playerId) ? {
                playerName: name, name: spec.name, valueType: spec.valueType, unit: spec.unit,
                value: {
                  playerId, statisticDefinitionId: id, statisticDefinitionVersionId: definition.current.id,
                  integerValue: null, decimalValue: null, booleanValue: null, textValue: null,
                },
              } : null);
              return <td key={id}>{row
                ? <ValueField row={row} label={`${name} · ${spec.name}`} change={(patch) => update(row, patch)} />
                : "—"}</td>;
            })}
          </tr>)}</tbody>
        </table>
      </div>}
      <p className="field-hint">Prázdná buňka znamená, že hodnota chybí. Skrytí sloupce hodnoty zachová.</p>
    </>}
  </fieldset>;
}

function cellKey(playerId: string, definitionId: string) {
  return `${playerId}:${definitionId}`;
}

export function RecordedStatistics({ statistics }: { statistics?: RecordedStatistic[] }) {
  if (!statistics?.length) return null;
  return <ul aria-label="Uložené statistiky">{statistics.map((row) => {
    const value = row.value.booleanValue === null ? row.value.integerValue ?? row.value.decimalValue ?? row.value.textValue
      : row.value.booleanValue ? "Ano" : "Ne";
    return <li key={`${row.value.playerId}:${row.value.statisticDefinitionId}`}>{row.playerName} · {row.name}: {value}{row.unit ? ` ${row.unit}` : ""}</li>;
  })}</ul>;
}
