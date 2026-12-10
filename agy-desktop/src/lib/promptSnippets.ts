/**
 * Persisted reusable prompt snippets store (`localStorage` key `tern:snippets:v1`).
 * Snippets stay purely client-side and never collide with reserved ACP auth commands.
 */

export const PROMPT_SNIPPETS_STORAGE_KEY = 'tern:snippets:v1';
export const MAX_PROMPT_SNIPPETS = 64;

const MAX_TRIGGER_LENGTH = 32;
const RESERVED_TRIGGERS = new Set(['logout']);

export interface PromptSnippet {
  id: string;
  /** Short slash trigger key (lowercase letters, digits, `-`, `_`; no leading `/`). */
  trigger: string;
  title: string;
  body: string;
  builtIn?: boolean;
  updatedAt: number;
}

export interface PromptSnippetInput {
  id?: string;
  trigger: string;
  title: string;
  body: string;
}

export interface PromptSnippetContext {
  branch?: string | null;
  project?: string | null;
  cwd?: string | null;
  date?: string | Date | null;
}

export const DEFAULT_PROMPT_SNIPPETS: readonly PromptSnippet[] = [
  {
    id: 'builtin_review_diff',
    trigger: 'review-diff',
    title: '审查当前变更',
    body: '请审查项目 {{project}}（分支 {{branch}}）当前的未提交变更，按严重程度列出潜在 Bug、边界条件、安全风险与缺失的测试，并给出最小可行修复建议。',
    builtIn: true,
    updatedAt: 0,
  },
  {
    id: 'builtin_explain_diff',
    trigger: 'explain-diff',
    title: '解释当前改动',
    body: '请简明总结项目 {{project}}（分支 {{branch}}）当前 diff 的核心意图、关键文件变更、行为影响以及需要重点验证的路径。',
    builtIn: true,
    updatedAt: 0,
  },
  {
    id: 'builtin_fix_tests',
    trigger: 'fix-tests',
    title: '修复失败测试',
    body: '请在工作目录 {{cwd}}（项目 {{project}}）定位最近失败的测试，先说明根因，再应用最小改动修复并重新运行相关测试验证。',
    builtIn: true,
    updatedAt: 0,
  },
];

function cloneDefaults(): PromptSnippet[] {
  return DEFAULT_PROMPT_SNIPPETS.map((item) => ({ ...item }));
}

export function normalizeSnippetTrigger(raw: string): string {
  return raw
    .trim()
    .replace(/^\/+/, '')
    .toLowerCase()
    .replace(/\s+/g, '-')
    .replace(/[^a-z0-9_-]/g, '')
    .slice(0, MAX_TRIGGER_LENGTH);
}

function sanitizeSnippetList(raw: unknown): PromptSnippet[] | null {
  if (!Array.isArray(raw)) return null;
  const seenTriggers = new Set<string>();
  const seenIds = new Set<string>();
  const result: PromptSnippet[] = [];

  for (const item of raw) {
    if (!item || typeof item !== 'object') continue;
    const rec = item as Record<string, unknown>;
    const trigger = typeof rec.trigger === 'string' ? normalizeSnippetTrigger(rec.trigger) : '';
    const title = typeof rec.title === 'string' ? rec.title.trim() : '';
    const body = typeof rec.body === 'string' ? rec.body.trim() : '';
    if (!trigger || RESERVED_TRIGGERS.has(trigger) || seenTriggers.has(trigger)) continue;
    if (!title || !body) continue;

    const rawId = typeof rec.id === 'string' && rec.id.trim() ? rec.id.trim() : `snip_${trigger}`;
    if (seenIds.has(rawId)) continue;
    seenTriggers.add(trigger);
    seenIds.add(rawId);

    const updatedAt =
      typeof rec.updatedAt === 'number' && Number.isFinite(rec.updatedAt) ? rec.updatedAt : 0;
    result.push({
      id: rawId,
      trigger,
      title,
      body,
      ...(rec.builtIn === true ? { builtIn: true } : {}),
      updatedAt,
    });
    if (result.length >= MAX_PROMPT_SNIPPETS) break;
  }

  return result;
}

export function loadPromptSnippets(): PromptSnippet[] {
  try {
    if (typeof localStorage === 'undefined') return cloneDefaults();
    const raw = localStorage.getItem(PROMPT_SNIPPETS_STORAGE_KEY);
    if (raw === null) return cloneDefaults();
    const parsed = sanitizeSnippetList(JSON.parse(raw));
    return parsed ?? cloneDefaults();
  } catch {
    return cloneDefaults();
  }
}

export function savePromptSnippets(snippets: readonly PromptSnippet[]): PromptSnippet[] {
  const sanitized = sanitizeSnippetList(snippets) ?? [];
  try {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(PROMPT_SNIPPETS_STORAGE_KEY, JSON.stringify(sanitized));
    }
  } catch {
    // Ignore storage quota or private-mode errors.
  }
  return sanitized;
}

export function upsertPromptSnippet(
  input: PromptSnippetInput,
  existing?: readonly PromptSnippet[]
): PromptSnippet[] {
  const trigger = normalizeSnippetTrigger(input.trigger);
  const title = input.title.trim();
  const body = input.body.trim();
  if (!trigger || RESERVED_TRIGGERS.has(trigger)) {
    throw new Error('触发词无效（仅支持字母、数字、连字符和下划线）。');
  }
  if (!title) {
    throw new Error('请输入模板标题。');
  }
  if (!body) {
    throw new Error('请输入模板正文。');
  }

  const list = existing ? [...existing] : loadPromptSnippets();
  const editIndex = input.id ? list.findIndex((item) => item.id === input.id) : -1;
  const conflict = list.find(
    (item, idx) => item.trigger === trigger && idx !== editIndex
  );
  if (conflict) {
    throw new Error(`触发词 /${trigger} 已存在。`);
  }

  const nextItem: PromptSnippet = {
    id:
      editIndex >= 0
        ? list[editIndex].id
        : input.id?.trim() || `snip_${Date.now()}_${Math.random().toString(36).slice(2, 7)}`,
    trigger,
    title,
    body,
    updatedAt: Date.now(),
  };

  if (editIndex >= 0) {
    list[editIndex] = nextItem;
  } else {
    list.unshift(nextItem);
  }
  return savePromptSnippets(list);
}

export function deletePromptSnippet(
  id: string,
  existing?: readonly PromptSnippet[]
): PromptSnippet[] {
  const list = existing ? [...existing] : loadPromptSnippets();
  return savePromptSnippets(list.filter((item) => item.id !== id));
}

export function resetPromptSnippets(): PromptSnippet[] {
  return savePromptSnippets(cloneDefaults());
}

function formatLocalDate(date: Date): string {
  const y = date.getFullYear();
  const m = String(date.getMonth() + 1).padStart(2, '0');
  const d = String(date.getDate()).padStart(2, '0');
  return `${y}-${m}-${d}`;
}

/**
 * Expands `{{branch}}`, `{{project}}`, `{{cwd}}`, and `{{date}}` placeholders
 * in a single pass so substituted values are never re-interpolated.
 */
export function expandPromptSnippet(
  body: string,
  ctx: PromptSnippetContext = {}
): string {
  const resolvedDate =
    ctx.date instanceof Date
      ? formatLocalDate(ctx.date)
      : typeof ctx.date === 'string' && ctx.date.trim()
        ? ctx.date.trim()
        : formatLocalDate(new Date());

  const values: Record<'branch' | 'project' | 'cwd' | 'date', string> = {
    branch: ctx.branch?.trim() ?? '',
    project: ctx.project?.trim() ?? '',
    cwd: ctx.cwd?.trim() ?? '',
    date: resolvedDate,
  };

  return body.replace(/\{\{\s*(branch|project|cwd|date)\s*\}\}/gi, (_match, rawKey: string) => {
    const key = rawKey.toLowerCase() as keyof typeof values;
    return values[key];
  });
}
