import { useRef, useState } from 'react';
import { Pencil, Plus, RotateCcw, Sparkles, Trash2, X } from 'lucide-react';
import { useImeComposition } from '../../lib/ime';
import {
  deletePromptSnippet,
  loadPromptSnippets,
  normalizeSnippetTrigger,
  resetPromptSnippets,
  upsertPromptSnippet,
  type PromptSnippet,
} from '../../lib/promptSnippets';

const TEMPLATE_VARS = ['{{branch}}', '{{project}}', '{{cwd}}', '{{date}}'] as const;

export function SnippetsSection() {
  const [snippets, setSnippets] = useState<PromptSnippet[]>(() => loadPromptSnippets());
  const [editingId, setEditingId] = useState<string | null>(null);
  const [formOpen, setFormOpen] = useState(false);
  const [trigger, setTrigger] = useState('');
  const [title, setTitle] = useState('');
  const [body, setBody] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [confirmReset, setConfirmReset] = useState(false);

  const ime = useImeComposition();
  const bodyRef = useRef<HTMLTextAreaElement>(null);

  const openCreate = () => {
    setEditingId(null);
    setTrigger('');
    setTitle('');
    setBody('');
    setError(null);
    setFormOpen(true);
  };

  const openEdit = (snippet: PromptSnippet) => {
    setEditingId(snippet.id);
    setTrigger(snippet.trigger);
    setTitle(snippet.title);
    setBody(snippet.body);
    setError(null);
    setFormOpen(true);
  };

  const closeForm = () => {
    setFormOpen(false);
    setEditingId(null);
    setError(null);
  };

  const insertToken = (token: string) => {
    const el = bodyRef.current;
    if (!el) {
      setBody((prev) => (prev ? `${prev} ${token}` : token));
      return;
    }
    const start = el.selectionStart ?? body.length;
    const end = el.selectionEnd ?? body.length;
    const next = `${body.slice(0, start)}${token}${body.slice(end)}`;
    setBody(next);
    requestAnimationFrame(() => {
      el.focus();
      const pos = start + token.length;
      el.setSelectionRange(pos, pos);
    });
  };

  const handleSave = () => {
    const cleanTrigger = normalizeSnippetTrigger(trigger);
    if (!cleanTrigger) {
      setError('触发词不能为空，仅支持小写字母、数字、连字符和下划线');
      return;
    }
    if (cleanTrigger === 'logout') {
      setError('保留命令 /logout 不可用作片段触发词');
      return;
    }
    if (!title.trim()) {
      setError('请输入片段名称');
      return;
    }
    if (!body.trim()) {
      setError('请输入片段正文内容');
      return;
    }
    try {
      const next = upsertPromptSnippet(
        {
          id: editingId ?? undefined,
          trigger: cleanTrigger,
          title: title.trim(),
          body: body.trim(),
        },
        snippets
      );
      setSnippets(next);
      closeForm();
    } catch (err) {
      setError((err as Error)?.message || '保存片段失败');
    }
  };

  const handleDelete = (id: string) => {
    const next = deletePromptSnippet(id, snippets);
    setSnippets(next);
    if (editingId === id) {
      closeForm();
    }
  };

  const handleReset = () => {
    const next = resetPromptSnippets();
    setSnippets(next);
    setConfirmReset(false);
    closeForm();
  };

  return (
    <section
      data-testid="settings-snippets-section"
      className="space-y-3 border-t border-[var(--border-subtle)] pt-5"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div>
          <div className="flex items-center gap-1.5 text-[13px] font-semibold text-[var(--ink-primary)]">
            <Sparkles className="h-4 w-4 text-[var(--accent)]" />
            <span>Prompt 常用片段 (Snippets)</span>
          </div>
          <p className="mt-0.5 mb-0 text-[11px] text-[var(--ink-muted)]">
            在输入框输入 <code className="font-mono">/</code> 或在命令面板快速插入，支持模板变量自动展开
          </p>
        </div>

        <div className="flex items-center gap-1.5">
          {confirmReset ? (
            <div className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2 py-1 text-[11px]">
              <span className="text-[var(--ink-secondary)]">恢复默认？</span>
              <button
                type="button"
                onClick={handleReset}
                className="rounded bg-[var(--warn-soft)] px-1.5 py-0.5 font-medium text-[var(--warn)] hover:opacity-90"
              >
                确认
              </button>
              <button
                type="button"
                onClick={() => setConfirmReset(false)}
                className="rounded px-1.5 py-0.5 text-[var(--ink-muted)] hover:text-[var(--ink-primary)]"
              >
                取消
              </button>
            </div>
          ) : (
            <button
              type="button"
              onClick={() => setConfirmReset(true)}
              title="恢复内置默认片段"
              className="inline-flex items-center gap-1 whitespace-nowrap rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]"
            >
              <RotateCcw className="h-3 w-3" />
              <span>恢复默认</span>
            </button>
          )}
          <button
            type="button"
            onClick={openCreate}
            className="inline-flex items-center gap-1 whitespace-nowrap rounded-lg bg-[var(--ink-primary)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--bg-surface)] hover:opacity-90"
          >
            <Plus className="h-3.5 w-3.5" />
            <span>新建片段</span>
          </button>
        </div>
      </div>

      {/* Add / Edit Inline Form */}
      {formOpen && (
        <div
          data-testid="snippet-editor-form"
          className="space-y-2.5 rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface-subtle)] p-3"
        >
          <div className="flex items-center justify-between">
            <span className="text-[12px] font-semibold text-[var(--ink-primary)]">
              {editingId ? '编辑片段' : '新建 Prompt 片段'}
            </span>
            <button
              type="button"
              onClick={closeForm}
              aria-label="Close snippet form"
              className="rounded p-0.5 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>

          <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
            <label className="block text-[11px] text-[var(--ink-muted)]">
              触发词 (不含前导 /)
              <input
                type="text"
                aria-label="Snippet trigger"
                value={trigger}
                onChange={(e) => {
                  setTrigger(e.target.value);
                  if (error) setError(null);
                }}
                {...ime.compositionProps}
                onKeyDown={(e) => {
                  if (ime.isComposing(e)) return;
                  if (e.key === 'Escape') {
                    e.stopPropagation();
                    closeForm();
                  }
                }}
                placeholder="例如 review-pr"
                className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[12px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
              />
            </label>
            <label className="block text-[11px] text-[var(--ink-muted)]">
              名称
              <input
                type="text"
                aria-label="Snippet title"
                value={title}
                onChange={(e) => {
                  setTitle(e.target.value);
                  if (error) setError(null);
                }}
                {...ime.compositionProps}
                onKeyDown={(e) => {
                  if (ime.isComposing(e)) return;
                  if (e.key === 'Escape') {
                    e.stopPropagation();
                    closeForm();
                  }
                }}
                placeholder="例如 审查当前分支变更"
                className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 text-[12px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
              />
            </label>
          </div>

          <label className="block text-[11px] text-[var(--ink-muted)]">
            片段正文
            <textarea
              ref={bodyRef}
              rows={3}
              aria-label="Snippet body"
              value={body}
              onChange={(e) => {
                setBody(e.target.value);
                if (error) setError(null);
              }}
              {...ime.compositionProps}
              onKeyDown={(e) => {
                if (ime.isComposing(e)) return;
                if (e.key === 'Escape') {
                  e.stopPropagation();
                  closeForm();
                } else if ((e.ctrlKey || e.metaKey) && e.key === 'Enter') {
                  e.preventDefault();
                  handleSave();
                }
              }}
              placeholder="输入可复用提示词内容，可点击下方变量芯片插入上下文…"
              className="mt-1 w-full resize-y rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 text-[12px] leading-relaxed text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
            />
          </label>

          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="flex flex-wrap items-center gap-1">
              <span className="text-[10.5px] text-[var(--ink-faint)]">插入变量:</span>
              {TEMPLATE_VARS.map((tok) => (
                <button
                  key={tok}
                  type="button"
                  onClick={() => insertToken(tok)}
                  className="rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10.5px] text-[var(--ink-secondary)] transition hover:border-[var(--border-strong)] hover:text-[var(--ink-primary)]"
                >
                  {tok}
                </button>
              ))}
            </div>

            <div className="flex items-center gap-1.5">
              <button
                type="button"
                onClick={closeForm}
                className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]"
              >
                取消
              </button>
              <button
                type="button"
                onClick={handleSave}
                className="rounded-lg bg-[var(--ink-primary)] px-3 py-1 text-[11.5px] font-medium text-[var(--bg-surface)] hover:opacity-90"
              >
                保存片段
              </button>
            </div>
          </div>

          {error && <div className="text-[11px] text-[var(--danger)]">{error}</div>}
        </div>
      )}

      {/* Snippet List */}
      <div className="space-y-1.5">
        {snippets.length === 0 ? (
          <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-4 text-center text-[12px] text-[var(--ink-faint)]">
            暂无已保存片段，点击「新建片段」或「恢复默认」。
          </div>
        ) : (
          snippets.map((snippet) => (
            <div
              key={snippet.id}
              data-testid={`snippet-row-${snippet.trigger}`}
              className="flex items-start justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-2"
            >
              <div className="min-w-0 flex-1">
                <div className="flex flex-wrap items-center gap-1.5">
                  <code className="rounded bg-[var(--accent-soft)] px-1.5 py-0.5 font-mono text-[11px] font-medium text-[var(--accent-ink)]">
                    /{snippet.trigger}
                  </code>
                  <span className="truncate text-[12px] font-medium text-[var(--ink-primary)]">
                    {snippet.title}
                  </span>
                </div>
                <p className="mt-1 mb-0 line-clamp-2 text-[11px] leading-relaxed text-[var(--ink-muted)]">
                  {snippet.body}
                </p>
              </div>
              <div className="flex shrink-0 items-center gap-1">
                <button
                  type="button"
                  onClick={() => openEdit(snippet)}
                  aria-label={`Edit snippet ${snippet.trigger}`}
                  title="编辑片段"
                  className="rounded-lg p-1.5 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                >
                  <Pencil className="h-3.5 w-3.5" />
                </button>
                <button
                  type="button"
                  onClick={() => handleDelete(snippet.id)}
                  aria-label={`Delete snippet ${snippet.trigger}`}
                  title="删除片段"
                  className="rounded-lg p-1.5 text-[var(--ink-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                >
                  <Trash2 className="h-3.5 w-3.5" />
                </button>
              </div>
            </div>
          ))
        )}
      </div>
    </section>
  );
}
