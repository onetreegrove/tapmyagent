// The wire order is newest first. Keep only displayable text in memory.
type Snapshot = {
  effectivePermission?: import("./permissions").Effective | null;
  desktopModel?: string | null;
  stoppedByHook?: boolean;
  inputRevision?: string | null;
  historyPartial?: boolean;
};
export type Page<T> = Snapshot & { data: T[]; nextCursor?: string | null };
export type Msg = { key: string; itemId?: string; user: boolean; text: string };
type Item = {
  id?: string;
  clientId?: string;
  type: string;
  text?: string;
  content?: { type?: string; text?: string }[];
};
export type Turn = { status?: string; id: string; items?: Item[] };
type Row = {
  attachments?: number;
  status?: string;
  clientId?: string;
  id: string;
  messages: Msg[];
};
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
      attachments: items?.reduce(
        (n, item) =>
          item.type === "userMessage"
            ? n +
              (item.content?.filter((c) => c.type && c.type !== "text")
                .length ?? 0)
            : n,
        0,
      ),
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
        const media = user
          ? item.content?.filter((c) =>
              ["image", "localImage", "audio", "localAudio"].includes(
                c.type ?? "",
              ),
            )
          : [];
        if (!text && media?.length)
          return [
            {
              key: id + ":" + index,
              itemId: item.id,
              user,
              text: "附件 · " + media.length + " 个",
            },
          ];
        return typeof text === "string" && text
          ? [{ key: id + ":" + index, itemId: item.id, user, text }]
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

// Browsing returns new objects even when no text has changed. Keep unchanged
// turns referentially stable for v-memo, and skip the entire render / scroll
// / encrypted reading-cache write when the full snapshot is identical.
export function reconcile(previous: Timeline, next: Timeline): Timeline {
  const byId = new Map(previous.rows.map((r) => [r.id, r]));
  const rows = next.rows.map((row) => {
    const old = byId.get(row.id);
    if (
      !old ||
      old === row ||
      old.status !== row.status ||
      old.clientId !== row.clientId ||
      old.attachments !== row.attachments ||
      old.messages.length !== row.messages.length
    )
      return row;
    return row.messages.every((m, i) => {
      const before = old.messages[i];
      return (
        m.key === before.key &&
        m.itemId === before.itemId &&
        m.user === before.user &&
        m.text === before.text
      );
    })
      ? old
      : row;
  });
  if (
    rows.length === previous.rows.length &&
    rows.every((r, i) => r === previous.rows[i]) &&
    previous.cursor === next.cursor &&
    previous.inputRevision === next.inputRevision &&
    previous.historyPartial === next.historyPartial &&
    previous.desktopModel === next.desktopModel &&
    previous.stoppedByHook === next.stoppedByHook &&
    previous.effectivePermission === next.effectivePermission
  )
    return previous;
  return { ...next, rows };
}

// Locate the exact public item, even when a task has several messages in one turn.
// Never fall back to matching text or an unrelated conversation.
export async function locateTurn(
  page: Timeline,
  turnId: string,
  itemId: string | undefined,
  older: (cursor: string) => Promise<Timeline>,
) {
  const seen = new Set<string>();
  let row = page.rows.find((t) => t.id === turnId);
  while (!row && page.cursor && !seen.has(page.cursor)) {
    seen.add(page.cursor);
    page = prepend(page, await older(page.cursor));
    row = page.rows.find((t) => t.id === turnId);
  }
  const message = itemId
    ? row?.messages.find((m) => m.itemId === itemId)
    : row?.messages[0];
  if (!message) throw Error("未能定位原消息，请重新搜索");
  return { page, key: message.key };
}

// Small display-only previews for the current pairing. Never reuse them as
// thread state, input revisions, pagination cursors or permission decisions.
export class ChatPreviews {
  private recent = new Map<string, { user: boolean; text: string }[]>();

  clear() {
    this.recent.clear();
  }

  get(id: string) {
    return this.recent.get(id) ?? [];
  }

  remember(id: string, page: Timeline) {
    this.recent.delete(id);
    if (page.historyPartial) return;
    const messages: { user: boolean; text: string }[] = [];
    outer: for (
      let i = page.rows.length - 1;
      i >= 0 && messages.length < 4;
      i--
    ) {
      const row = page.rows[i].messages;
      for (let j = row.length - 1; j >= 0 && messages.length < 4; j--) {
        const { user, text } = row[j];
        if (text.length > 4096) {
          messages.unshift({ user, text: "… " + text.slice(-4096) });
          break outer;
        }
        messages.unshift({ user, text });
      }
    }
    if (messages.length) this.recent.set(id, messages);
    if (this.recent.size > 5)
      this.recent.delete(this.recent.keys().next().value!);
  }
}
