import type { Thread } from "./demo";
import { invoke } from "@tauri-apps/api/core";

export type ProjectGroup = { key: string; name: string; folders: string[] };
export type Directory = { data: Thread[]; projects: ProjectGroup[] };
export type Change =
  | { kind: "rename"; name: string; previous?: string }
  | { kind: "archive" }
  | { kind: "restore" };

export const title = (t: Thread) => t.name || t.preview || t.id;
export const project = (t: Thread) =>
  t.projectName || t.cwd?.split(/[\\/]/).filter(Boolean).pop() || "未分组";

export function directory(profile: string, engine: string, archived: boolean) {
  const today = new Date();
  const dayStarts = [0, 1, 6, 29].map((days) => {
    const d = new Date(today);
    d.setDate(d.getDate() - days);
    d.setHours(0, 0, 0, 0);
    return d.getTime() / 1000;
  });
  return invoke<Directory>("thread_directory", {
    profile,
    request: {
      engine,
      archived,
      zoneId: Intl.DateTimeFormat().resolvedOptions().timeZone || "local",
      dayStarts,
    },
  });
}

export function groupThreads(data: Directory, query: string, grouped: boolean) {
  const term = query.trim().toLowerCase();
  const folders = new Map(data.projects.map((p) => [p.key, p]));
  const matches = (s?: string) => !!s?.toLowerCase().includes(term);
  const hits = new Set(
    data.projects
      .filter((p) => matches(p.name) || p.folders.some(matches))
      .map((p) => p.key),
  );
  const groups = new Map<
    string,
    { key: string; name: string; path: string; rows: Thread[] }
  >();
  for (const t of data.data) {
    const id =
      t.projectKey || (t.projectId ? "p:" + t.projectId : "d:" + (t.cwd ?? ""));
    if (
      term &&
      !hits.has(id) &&
      ![title(t), t.preview, t.cwd, project(t)].some(matches)
    )
      continue;
    const key = grouped ? id : "all";
    let group = groups.get(key);
    if (!group) {
      const p = folders.get(id);
      group = {
        key,
        name: p?.name || project(t),
        path: p?.folders[0] || t.cwd || "",
        rows: [],
      };
      groups.set(key, group);
    }
    group.rows.push(t);
  }
  return [...groups.values()];
}

export function changedRows(rows: Thread[], target: Thread, change: Change) {
  const rest = rows.filter((t) => t.id !== target.id);
  if (change.kind === "archive") return rest;
  if (change.kind === "restore")
    return [{ ...target, archived: false }, ...rest];
  return rows.map((t) =>
    t.id === target.id ? { ...t, name: change.name } : t,
  );
}

// Keep a selected hit reachable when a search or a project is closed.
export function withFocus(rows: Thread[], focus: Thread) {
  return rows.some((t) => t.id === focus.id) ? rows : [focus, ...rows];
}

export type Hit = {
  engine: string;
  id: string;
  title: string;
  project?: string;
  snippet?: string;
  turnId?: string;
  itemId?: string;
};
