import type { SlashCommandItem } from '../types/models';

export const BUILTIN_SLASH_COMMANDS: SlashCommandItem[] = [
  { name: 'btw', description: '临时侧边提问（不打断主任务、不污染主对话上下文）', source: 'builtin' },
  { name: 'compact', description: '压缩对话历史以释放上下文窗口', source: 'builtin' },
  { name: 'plan', description: '修改文件前先起草分步实现计划', source: 'builtin' },
  { name: 'goal', description: '自主执行多步骤目标直至验证完成', source: 'builtin' },
  { name: 'swarm', description: '在共享消息板上协作调度并行代理', source: 'builtin' },
];

export interface SlashTrigger {
  query: string;
  startIndex: number;
  endIndex: number;
}

export interface MentionTrigger {
  query: string;
  startIndex: number;
  endIndex: number;
}

/**
 * Detects an active `/command` trigger at the beginning of the composer input before the cursor.
 */
export function detectSlashTrigger(text: string, cursorPos: number): SlashTrigger | null {
  const before = text.slice(0, cursorPos);
  if (!before.startsWith('/')) return null;
  if (/\s/.test(before)) return null;
  return {
    query: before.slice(1).toLowerCase(),
    startIndex: 0,
    endIndex: cursorPos,
  };
}

/**
 * Merges live ACP `available_commands` with builtin fallback hints and filters by prefix/substring.
 */
export function filterSlashCommands(
  liveCommands: SlashCommandItem[],
  query: string
): SlashCommandItem[] {
  const byName = new Map<string, SlashCommandItem>();
  for (const cmd of liveCommands) {
    byName.set(cmd.name.toLowerCase(), cmd);
  }
  for (const b of BUILTIN_SLASH_COMMANDS) {
    if (!byName.has(b.name.toLowerCase())) {
      byName.set(b.name.toLowerCase(), b);
    }
  }
  const all = Array.from(byName.values());
  const q = query.trim().toLowerCase();
  if (!q) return all;
  return all
    .filter(
      (c) => c.name.toLowerCase().includes(q) || c.description.toLowerCase().includes(q)
    )
    .sort((a, b) => {
      const aPrefix = a.name.toLowerCase().startsWith(q) ? 0 : 1;
      const bPrefix = b.name.toLowerCase().startsWith(q) ? 0 : 1;
      if (aPrefix !== bPrefix) return aPrefix - bPrefix;
      return a.name.localeCompare(b.name);
    });
}

/**
 * Detects an active `@path` file/folder mention token immediately preceding the cursor.
 */
export function detectMentionTrigger(text: string, cursorPos: number): MentionTrigger | null {
  const before = text.slice(0, cursorPos);
  const match = /(?:^|\s)@([^\s@]*)$/.exec(before);
  if (!match) return null;
  const query = match[1] ?? '';
  const atPos = before.lastIndexOf('@');
  if (atPos < 0) return null;
  return {
    query,
    startIndex: atPos,
    endIndex: cursorPos,
  };
}

export function filterMentionPaths(paths: string[], query: string, limit = 12): string[] {
  const q = query.trim().toLowerCase();
  if (!q) return paths.slice(0, limit);
  const scored: { path: string; score: number }[] = [];
  for (const p of paths) {
    const low = p.toLowerCase();
    const base = low.split('/').pop() ?? low;
    if (base.startsWith(q)) {
      scored.push({ path: p, score: 0 });
    } else if (base.includes(q)) {
      scored.push({ path: p, score: 1 });
    } else if (low.includes(q)) {
      scored.push({ path: p, score: 2 });
    }
  }
  scored.sort((a, b) => a.score - b.score || a.path.length - b.path.length || a.path.localeCompare(b.path));
  return scored.slice(0, limit).map((s) => s.path);
}
