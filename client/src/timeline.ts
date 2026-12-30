// The wire order is newest first. Keep only displayable text in memory.
type Snapshot = {
  desktopModel?: string | null;
  stoppedByHook?: boolean;
  inputRevision?: string | null;
  historyPartial?: boolean;
};
export type Page<T> = Snapshot & { data: T[]; nextCursor?: string | null };
export type Msg = { key: string; user: boolean; text: string };
type Item = {
  clientId?: string;
  type: string;
  text?: string;
  content?: { text?: string }[];
};
export type Turn = { status?: string; id: string; items?: Item[] };
type Row = { status?: string; clientId?: string; id: string; messages: Msg[] };
export type Timeline = Snapshot & { rows: Row[]; cursor?: string };

export function distinct<T extends { id: string }>(rows: T[]): T[] {
  const seen = new Set<string>();
  return rows.filter((row) => {
    if (!row.id || seen.has(row.id)) return false;
    seen.add(row.id);
    return true;
  });
}

export function decode(page: Page<Turn>): Timeline {
  const rows = distinct(page.data)
    .reverse()
    .map(({ id, status, items }) => ({
      status,
      id,
      clientId: items?.find((i) => i.type === "userMessage")?.clientId,
      messages: (items ?? []).flatMap((item, index) => {
        const user = item.type === "userMessage";
        const text = user
          ? item.content
              ?.map((c) => c.text)
              .filter(Boolean)
              .join("\n")
          : item.type === "agentMessage"
            ? item.text
            : undefined;
        return typeof text === "string" && text
          ? [{ key: id + ":" + index, user, text }]
          : [];
      }),
    }));
  return {
    rows,
    inputRevision: page.inputRevision,
    desktopModel: page.desktopModel,
    historyPartial: page.historyPartial,
    cursor: page.nextCursor || undefined,
  };
}

export function prepend(current: Timeline, older: Timeline): Timeline {
  const ids = new Set(current.rows.map((row) => row.id));
  return {
    ...current,
    rows: [...older.rows.filter((row) => !ids.has(row.id)), ...current.rows],
    cursor: older.cursor === current.cursor ? undefined : older.cursor,
  };
}

// Replace the overlapping tail, including a still-growing last turn.
// Never concatenate unrelated pages when a long interruption left a gap.
export function update(current: Timeline, latest: Timeline): Timeline {
  if (!latest.cursor || !latest.rows.length) return latest;
  const first = current.rows.findIndex((r) => r.id === latest.rows[0].id);
  if (first <= 0) return latest;
  return {
    ...latest,
    rows: distinct([...current.rows.slice(0, first), ...latest.rows]),
    cursor: current.cursor,
  };
}

// Read up to four more pages after an interruption, stopping as soon as
// the newest page overlaps the displayed history. Never follow a cursor loop.
export async function catchUp(
  current: Timeline,
  recent: Timeline,
  read: (cursor: string) => Promise<Timeline>,
) {
  if (!current.rows.length) return recent;
  const known = new Set(current.rows.map((row) => row.id));
  const visited = new Set<string>();
  while (recent.cursor && visited.size < 4 && !known.has(recent.rows[0]?.id)) {
    if (visited.has(recent.cursor)) break;
    visited.add(recent.cursor);
    recent = prepend(recent, await read(recent.cursor));
  }
  return update(current, recent);
}
