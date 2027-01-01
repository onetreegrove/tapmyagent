import type { Timeline } from "./timeline";

export type Position = {
  message?: string;
  offset: number;
  top: number;
};
export type Reading = {
  page: Timeline;
  position?: Position;
  unread?: boolean;
  local?: boolean;
};

// Only active-pairing, in-memory reading state. No draft, attachment bytes,
// authorization, input revision or model choice may be restored from here.
export class ReadingSessions {
  private entries = new Map<string, Reading & { weight: number }>();
  private total = 0;

  clear() {
    this.entries.clear();
    this.total = 0;
  }

  get(id: string) {
    const entry = this.entries.get(id);
    if (entry) {
      this.entries.delete(id);
      this.entries.set(id, entry);
    }
    return entry;
  }

  private remove(id: string) {
    this.total -= this.entries.get(id)?.weight ?? 0;
    this.entries.delete(id);
  }

  remember(id: string, page: Timeline) {
    this.remove(id);
    if (!page.rows.length || page.historyPartial || page.rows.length > 200)
      return;
    let weight = 0,
      count = 0;
    for (const row of page.rows) {
      for (const m of row.messages) {
        weight += m.text.length;
        if (++count > 400 || weight > 512 * 1024) return;
      }
    }
    // Reuse immutable rows. The cursor belongs only to this exact history
    // and is unavailable to the UI until a fresh overlapping page arrives.
    this.entries.set(id, {
      page: { rows: page.rows, cursor: page.cursor },
      weight,
    });
    this.total += weight;
    while (this.entries.size > 8 || this.total > 2 * 1024 * 1024)
      this.remove(this.entries.keys().next().value!);
  }
}

// Encrypted, opt-in copies have no authoritative turn or message identifiers.
// Never merge synthetic rows with live history.
export function localReading(
  messages: { user: boolean; text: string }[],
): Reading {
  return {
    local: true,
    page: {
      rows: messages.map(({ user, text }, i) => ({
        id: "copy:" + i,
        messages: [{ key: "copy:" + i, user, text }],
      })),
    },
  };
}
