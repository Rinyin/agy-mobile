import type { AgentActivity, SessionSummary } from '../types/models';

/**
 * Client-side registry of subagent / Swarm-worker sessions that were inspected from the
 * Swarm panel. The bridge stores these children as ordinary sessions (without a
 * parent_session_id), so the desktop keeps its own childId -> parentId map to keep them
 * out of the top-level thread list.
 */
export const CHILD_SESSIONS_STORAGE_KEY = 'tern-child-sessions-v1';

/** serverId -> (childSessionId -> parentSessionId) */
export type ChildSessionRegistry = Record<string, Record<string, string>>;

export function loadChildSessionRegistry(): ChildSessionRegistry {
  if (typeof window === 'undefined' || !window.localStorage) return {};
  try {
    const raw = window.localStorage.getItem(CHILD_SESSIONS_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as unknown;
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
    const out: ChildSessionRegistry = {};
    for (const [srv, map] of Object.entries(parsed as Record<string, unknown>)) {
      if (!srv.trim() || !map || typeof map !== 'object' || Array.isArray(map)) continue;
      const inner: Record<string, string> = {};
      for (const [child, parent] of Object.entries(map as Record<string, unknown>)) {
        if (child.trim() && typeof parent === 'string') inner[child] = parent;
      }
      out[srv] = inner;
    }
    return out;
  } catch {
    return {};
  }
}

export function saveChildSessionRegistry(registry: ChildSessionRegistry): void {
  if (typeof window === 'undefined' || !window.localStorage) return;
  try {
    window.localStorage.setItem(CHILD_SESSIONS_STORAGE_KEY, JSON.stringify(registry));
  } catch {
    // ignore storage quota / privacy errors
  }
}

export function registerChildSession(
  registry: ChildSessionRegistry,
  serverId: string,
  childSessionId: string,
  parentSessionId: string
): ChildSessionRegistry {
  const child = childSessionId.trim();
  if (!serverId || !child || child === parentSessionId) return registry;
  if (registry[serverId]?.[child] === parentSessionId) return registry;
  return {
    ...registry,
    [serverId]: { ...(registry[serverId] ?? {}), [child]: parentSessionId },
  };
}

/** Collect child (subagent / Swarm worker) session ids reported by an activity snapshot. */
export function childIdsFromActivity(activity: AgentActivity | null | undefined, selfId = ''): string[] {
  if (!activity) return [];
  const ids: string[] = [];
  for (const sub of activity.subagents ?? []) {
    const id = (sub.id || '').trim();
    if (id && id !== selfId) ids.push(id);
  }
  for (const m of activity.swarm?.members ?? []) {
    const id = (m.conversation_id || '').trim();
    if (id && id !== selfId) ids.push(id);
  }
  return ids;
}

/**
 * Union of (a) child ids announced by every known session's agent activity and
 * (b) the persisted inspected-children registry for this server.
 */
export function collectChildSessionIds(
  serverId: string,
  sessions: SessionSummary[],
  activityByKey: Record<string, AgentActivity>,
  registry: ChildSessionRegistry
): Set<string> {
  const out = new Set<string>(Object.keys(registry[serverId] ?? {}));
  for (const sess of sessions) {
    const activity = activityByKey[`${serverId}::${sess.session_id}`] ?? sess.agent_activity ?? null;
    for (const id of childIdsFromActivity(activity, sess.session_id)) out.add(id);
  }
  return out;
}
