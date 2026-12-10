import { useEffect, useMemo, useRef, useState } from 'react';
import { Keyboard, Search, X } from 'lucide-react';
import { fuzzyMatch } from '../../lib/fuzzy';
import {
  formatChordTokens,
  isImeComposing,
  isMacPlatform,
  SHORTCUTS,
  type ShortcutCategory,
  type ShortcutDescriptor,
} from '../../lib/keybindings';

interface ShortcutCheatsheetModalProps {
  onClose: () => void;
}

const CATEGORY_ORDER: readonly ShortcutCategory[] = [
  'navigation',
  'composer',
  'inspector',
  'session',
];

const CATEGORY_META: Record<ShortcutCategory, { title: string; titleZh: string; badge?: string }> = {
  navigation: { title: 'Navigation', titleZh: '导航与跳转' },
  session: { title: 'Sessions & Dialogs', titleZh: '对话与窗口' },
  inspector: { title: 'Inspector & Terminal', titleZh: '检查器与终端' },
  composer: { title: 'Composer', titleZh: '输入框内快捷键', badge: 'Composer' },
};

interface CategorySection {
  category: ShortcutCategory;
  meta: { title: string; titleZh: string; badge?: string };
  items: ShortcutDescriptor[];
}

function KeycapChord({ chord, isMac }: { chord: string; isMac: boolean }) {
  const tokens = formatChordTokens(chord, isMac);
  return (
    <span className="inline-flex items-center gap-0.5">
      {tokens.map((tok, i) => (
        <kbd
          key={`${chord}_${i}`}
          className="inline-flex min-w-[20px] items-center justify-center rounded-md border border-[var(--border-card)] bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10.5px] font-medium leading-none text-[var(--ink-secondary)] shadow-[var(--shadow-card)]"
        >
          {tok}
        </kbd>
      ))}
    </span>
  );
}

/**
 * Packs non-empty shortcut category cards into two visually balanced vertical columns
 * so left and right heights stay symmetrical across default and filtered states.
 */
function balanceSectionsIntoColumns(sections: readonly CategorySection[]): [CategorySection[], CategorySection[]] {
  const left: CategorySection[] = [];
  const right: CategorySection[] = [];
  let leftWeight = 0;
  let rightWeight = 0;

  for (const sec of sections) {
    // Card header adds ~1.5 rows of vertical weight
    const weight = sec.items.length + 1.5;
    if (leftWeight <= rightWeight) {
      left.push(sec);
      leftWeight += weight;
    } else {
      right.push(sec);
      rightWeight += weight;
    }
  }
  return [left, right];
}

export function ShortcutCheatsheetModal({ onClose }: ShortcutCheatsheetModalProps) {
  const [query, setQuery] = useState('');
  const inputRef = useRef<HTMLInputElement>(null);
  const isMac = useMemo(() => isMacPlatform(), []);

  useEffect(() => {
    inputRef.current?.focus();
  }, []);

  // Capture Escape so closing the cheatsheet never bubbles down to composer turn cancel.
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (isImeComposing(e)) return;
      if (e.key === 'Escape') {
        e.preventDefault();
        e.stopPropagation();
        onClose();
      }
    };
    window.addEventListener('keydown', onKeyDown, true);
    return () => window.removeEventListener('keydown', onKeyDown, true);
  }, [onClose]);

  const grouped = useMemo<CategorySection[]>(() => {
    const q = query.trim();
    const byCat = new Map<ShortcutCategory, ShortcutDescriptor[]>();
    for (const cat of CATEGORY_ORDER) {
      byCat.set(cat, []);
    }

    for (const item of SHORTCUTS) {
      if (q) {
        const meta = CATEGORY_META[item.category];
        const haystack = [
          item.label,
          item.labelZh,
          item.description ?? '',
          item.chord,
          ...(item.altChords ?? []),
          meta.title,
          meta.titleZh,
        ].join(' ');
        if (!fuzzyMatch(q, haystack)) continue;
      }
      byCat.get(item.category)?.push(item);
    }

    return CATEGORY_ORDER.map((category) => ({
      category,
      meta: CATEGORY_META[category],
      items: byCat.get(category) ?? [],
    })).filter((section) => section.items.length > 0);
  }, [query]);

  const [leftCol, rightCol] = useMemo(() => balanceSectionsIntoColumns(grouped), [grouped]);

  const totalShown = useMemo(
    () => grouped.reduce((sum, sec) => sum + sec.items.length, 0),
    [grouped]
  );

  const renderSection = ({ category, meta, items }: CategorySection) => (
    <section
      key={category}
      aria-label={meta.title}
      className="flex flex-col rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/70 p-3.5"
    >
      <div className="mb-2 flex items-center justify-between gap-2">
        <div className="flex items-baseline gap-1.5">
          <h3 className="m-0 text-[11.5px] font-semibold uppercase tracking-wider text-[var(--ink-secondary)]">
            {meta.title}
          </h3>
          <span className="text-[11px] text-[var(--ink-faint)]">{meta.titleZh}</span>
        </div>
        {meta.badge && (
          <span className="rounded-md bg-[var(--accent-soft)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--accent-ink)]">
            {meta.badge}
          </span>
        )}
      </div>

      <div className="divide-y divide-[var(--border-subtle)]">
        {items.map((item) => (
          <div
            key={item.id}
            className="flex items-start justify-between gap-2.5 py-1.5 first:pt-0.5 last:pb-0.5"
          >
            <div className="min-w-0">
              <div className="flex flex-wrap items-baseline gap-x-1.5 text-[12px] font-medium leading-snug text-[var(--ink-primary)]">
                <span>{item.label}</span>
                <span className="text-[11px] font-normal text-[var(--ink-muted)]">
                  {item.labelZh}
                </span>
              </div>
              {item.description && (
                <div className="mt-0.5 text-[10.5px] leading-snug text-[var(--ink-faint)]">
                  {item.description}
                </div>
              )}
            </div>

            <div className="flex shrink-0 flex-wrap items-center justify-end gap-1 pt-0.5">
              <KeycapChord chord={item.chord} isMac={isMac} />
              {item.altChords?.map((alt) => (
                <span key={alt} className="inline-flex items-center gap-1">
                  <span className="text-[10px] text-[var(--ink-faint)]">/</span>
                  <KeycapChord chord={alt} isMac={isMac} />
                </span>
              ))}
            </div>
          </div>
        ))}
      </div>
    </section>
  );

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-[var(--bg-overlay)] p-4 backdrop-blur-[2px]"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-label="Keyboard Shortcuts"
        className="flex max-h-[86vh] w-full max-w-3xl flex-col overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-[var(--shadow-popover)]"
      >
        {/* Header */}
        <div className="flex shrink-0 items-center justify-between gap-3 border-b border-[var(--border-subtle)] px-5 py-3.5">
          <div className="flex items-center gap-2.5">
            <span className="flex h-8 w-8 items-center justify-center rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] text-[var(--ink-secondary)]">
              <Keyboard className="h-4 w-4" strokeWidth={1.75} />
            </span>
            <div>
              <h2 className="m-0 text-[15px] font-semibold text-[var(--ink-primary)]">
                Keyboard Shortcuts · 快捷键速查表
              </h2>
              <p className="mt-0.5 mb-0 text-[12px] text-[var(--ink-muted)]">
                Physical-key shortcuts safe with CJK IME &amp; {isMac ? 'macOS' : 'Windows / Linux'} layouts
              </p>
            </div>
          </div>

          <button
            type="button"
            onClick={onClose}
            aria-label="Close keyboard shortcuts"
            className="flex h-7 w-7 items-center justify-center rounded-lg text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        {/* Search Filter */}
        <div className="flex shrink-0 items-center gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/60 px-5 py-2.5">
          <Search className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
          <input
            ref={inputRef}
            type="text"
            aria-label="Filter keyboard shortcuts"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            onKeyDown={(e) => {
              if (isImeComposing(e)) return;
              if (e.key === 'Escape') {
                e.preventDefault();
                e.stopPropagation();
                onClose();
              }
            }}
            placeholder="Filter shortcuts by action, 中文, or key (e.g. find, diff, terminal, 队列)…"
            className="flex-1 bg-transparent text-[12.5px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:outline-none"
          />
          {query && (
            <button
              type="button"
              onClick={() => {
                setQuery('');
                inputRef.current?.focus();
              }}
              aria-label="Clear filter"
              className="rounded p-0.5 text-[var(--ink-faint)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          )}
          <span className="shrink-0 font-mono text-[11px] text-[var(--ink-faint)]">
            {totalShown} / {SHORTCUTS.length}
          </span>
        </div>

        {/* Balanced 2-Column Shortcut Layout */}
        <div className="min-h-0 flex-1 overflow-y-auto p-5">
          {grouped.length === 0 ? (
            <div className="py-12 text-center text-[12.5px] text-[var(--ink-faint)]">
              No shortcuts match &ldquo;{query}&rdquo;.
            </div>
          ) : (
            <div className="grid grid-cols-1 items-start gap-4 md:grid-cols-2">
              <div className="flex flex-col gap-4">{leftCol.map(renderSection)}</div>
              {rightCol.length > 0 && (
                <div className="flex flex-col gap-4">{rightCol.map(renderSection)}</div>
              )}
            </div>
          )}
        </div>

        {/* Footer */}
        <div className="flex shrink-0 items-center justify-between border-t border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/50 px-5 py-2 text-[11px] text-[var(--ink-faint)]">
          <span>Tip: Press ? anywhere outside text fields to toggle this sheet.</span>
          <span className="inline-flex items-center gap-1">
            <kbd className="rounded border border-[var(--border-card)] bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10px] text-[var(--ink-muted)]">
              Esc
            </kbd>
            <span>to close</span>
          </span>
        </div>
      </div>
    </div>
  );
}
