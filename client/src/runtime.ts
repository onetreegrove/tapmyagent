import type { Change } from "./project";
export type Activity = {
  title: string;
  detail: string;
  turn?: string;
  status?: string;
  id?: string;
  process?: string;
};
export function appendActivity(previous: Activity[], row: Activity) {
  const rows = previous.slice();
  const index = rows.findIndex(
    (v) =>
      v.turn === row.turn &&
      v.title === row.title &&
      v.id === row.id &&
      v.process === row.process,
  );
  if (index < 0 || !row.id) rows.push(row);
  else
    rows[index] = row.process
      ? { ...row, detail: (rows[index].detail + row.detail).slice(-2048) }
      : row;
  return rows.slice(-64);
}
export function groups(changes: Change[]) {
  const data = new Map<
    string,
    {
      turn: string;
      files: Set<string>;
      rows: Change[];
      plus: number;
      minus: number;
      missing: number;
    }
  >();
  for (const change of changes) {
    const turn = change.turn ?? "";
    let group = data.get(turn);
    if (!group) {
      group = {
        turn,
        files: new Set(),
        rows: [],
        plus: 0,
        minus: 0,
        missing: 0,
      };
      data.set(turn, group);
    }
    group.rows.push(change);
    group.files.add(change.path);
    if (!change.diff) {
      group.missing++;
      continue;
    }
    let hunk = false;
    for (const line of change.diff.split("\n")) {
      if (line.startsWith("@@")) hunk = true;
      if (!hunk && /^(---|\+\+\+)\s/.test(line)) continue;
      if (line.startsWith("+")) group.plus++;
      if (line.startsWith("-")) group.minus++;
    }
  }
  return [...data.values()];
}
