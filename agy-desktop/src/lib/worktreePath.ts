/**
 * Shared case-insensitive Git worktree path helpers for Tern desktop.
 * Preserves backend-native path separators and casing on returned values.
 */

export interface SessionWorktreeSource {
  worktree_path?: string | null;
  cwd?: string | null;
}

export interface EffectiveWorktreeInput {
  session?: SessionWorktreeSource | null;
  projectRoot?: string | null;
  draftWorktreePath?: string | null;
}

const WORKTREES_SEGMENT = '/.worktrees/';

/** Normalizes backslashes to forward slashes and strips redundant trailing slashes. */
export function normalizePathSlashes(input: string): string {
  const trimmed = input.trim().replace(/\\/g, '/');
  if (!trimmed) return '';
  if (/^\/+$/.test(trimmed)) return '/';
  if (/^[a-zA-Z]:\/+$/.test(trimmed)) return `${trimmed.slice(0, 2)}/`;
  return trimmed.replace(/\/+$/, '');
}

function stripTrailingSlashesKeepSep(input: string): string {
  const trimmed = input.trim();
  if (!trimmed) return '';
  if (/^[\\/]+$/.test(trimmed)) return trimmed[0];
  if (/^[a-zA-Z]:[\\/]+$/.test(trimmed)) return trimmed.slice(0, 3);
  return trimmed.replace(/[\\/]+$/, '');
}

/**
 * Derives the linked worktree root path for a session, preferring explicit
 * `session.worktree_path` and otherwise matching `<projectRoot>/.worktrees/<slug>`
 * case-insensitively across POSIX, macOS, and Windows separators.
 */
export function deriveSessionWorktreePath(
  session: SessionWorktreeSource | null | undefined,
  projectRoot?: string | null
): string | undefined {
  if (!session) return undefined;
  const explicit = session.worktree_path?.trim();
  if (explicit) return explicit;

  const rawCwd = session.cwd ? stripTrailingSlashesKeepSep(session.cwd) : '';
  const normRoot = projectRoot ? normalizePathSlashes(projectRoot) : '';
  if (!rawCwd || !normRoot) return undefined;

  const normCwd = rawCwd.replace(/\\/g, '/');
  const rootPrefix = normRoot.endsWith('/') ? normRoot.slice(0, -1) : normRoot;
  const marker = `${rootPrefix}${WORKTREES_SEGMENT}`;
  if (!normCwd.toLowerCase().startsWith(marker.toLowerCase())) {
    return undefined;
  }

  const rest = normCwd.slice(marker.length);
  const slashIdx = rest.indexOf('/');
  const slug = slashIdx === -1 ? rest : rest.slice(0, slashIdx);
  if (!slug || slug === '.' || slug === '..') {
    return undefined;
  }

  // `replace(/\\/g, '/')` preserves character offsets 1:1 with `rawCwd`.
  return rawCwd.slice(0, marker.length + slug.length);
}

/**
 * Resolves the effective linked worktree path for either an active session or
 * a draft workspace (when `session` is null/undefined).
 * Rejects draft worktree paths located inside a different project's `.worktrees/`.
 */
export function resolveEffectiveWorktreePath(
  input: EffectiveWorktreeInput
): string | undefined {
  if (input.session) {
    return deriveSessionWorktreePath(input.session, input.projectRoot);
  }

  const draft = input.draftWorktreePath?.trim();
  if (!draft) return undefined;

  const normRoot = input.projectRoot ? normalizePathSlashes(input.projectRoot) : '';
  if (normRoot) {
    const normDraft = normalizePathSlashes(draft);
    if (normDraft.toLowerCase() === normRoot.toLowerCase()) {
      return undefined;
    }
    const wtIdx = normDraft.toLowerCase().indexOf(WORKTREES_SEGMENT);
    if (wtIdx !== -1) {
      const draftOwnerRoot = normDraft.slice(0, wtIdx) || '/';
      const expectedRoot = normRoot.endsWith('/') && normRoot.length > 1 ? normRoot.slice(0, -1) : normRoot;
      if (draftOwnerRoot.toLowerCase() !== expectedRoot.toLowerCase()) {
        return undefined;
      }
      const rest = normDraft.slice(wtIdx + WORKTREES_SEGMENT.length);
      const slug = rest.split('/')[0];
      if (!slug || slug === '.' || slug === '..') {
        return undefined;
      }
      const rawDraft = stripTrailingSlashesKeepSep(draft);
      return rawDraft.slice(0, wtIdx + WORKTREES_SEGMENT.length + slug.length);
    }
  }

  return draft;
}

/**
 * Formats a compact human-readable slug from a worktree path.
 */
export function formatWorktreeSlug(
  worktreePath: string | null | undefined,
  opts?: { stripWorktreePrefix?: boolean }
): string {
  if (!worktreePath) return '';
  const norm = normalizePathSlashes(worktreePath);
  if (!norm || norm === '/' || /^[a-zA-Z]:\/$/.test(norm)) return '';

  const lower = norm.toLowerCase();
  const wtIdx = lower.lastIndexOf(WORKTREES_SEGMENT);
  let slug: string;
  if (wtIdx !== -1) {
    const rest = norm.slice(wtIdx + WORKTREES_SEGMENT.length);
    slug = rest.split('/')[0] ?? '';
  } else {
    const parts = norm.split('/').filter(Boolean);
    slug = parts[parts.length - 1] ?? '';
  }

  if (opts?.stripWorktreePrefix && /^worktree-.+/i.test(slug)) {
    return slug.slice('worktree-'.length);
  }
  return slug;
}
