/**
 * Central declarative keyboard shortcut registry & physical `event.code` matcher.
 * Adapted from pingdotgg/t3code `keybindings.ts` / `keybindingMatching.ts` (MIT)
 * and generalaction/emdash `chord.ts` (Apache-2.0).
 */

import { useEffect, useRef } from 'react';
import { isImeComposing, type ImeKeyLike } from './ime';

export { isImeComposing, type ImeKeyLike };

export type ShortcutCategory = 'navigation' | 'session' | 'inspector' | 'composer';

export type ShortcutId =
  | 'palette.open'
  | 'palette.quickOpen'
  | 'conversation.find'
  | 'shortcuts.open'
  | 'sidebar.toggle'
  | 'sidebar.filter'
  | 'composer.focus'
  | 'session.new'
  | 'session.next'
  | 'session.prev'
  | 'session.jumpRange'
  | 'terminal.toggle'
  | 'inspector.toggle'
  | 'inspector.diff'
  | 'inspector.files'
  | 'inspector.git'
  | 'inspector.swarm'
  | 'settings.open'
  | 'modal.close'
  // Display-only composer-local shortcuts shown in ShortcutCheatsheetModal
  | 'composer.send'
  | 'composer.newline'
  | 'composer.queue'
  | 'composer.editQueued'
  | 'composer.stop'
  | 'composer.mention'
  | 'composer.slash';

export interface ShortcutDescriptor {
  id: ShortcutId;
  category: ShortcutCategory;
  chord: string;
  altChords?: readonly string[];
  when?: string;
  label: string;
  labelZh: string;
  description?: string;
  descriptionZh?: string;
  displayOnly?: boolean;
}

export interface KeybindingContext {
  noModal: boolean;
  modalOpen: boolean;
  notTyping: boolean;
  terminalFocus: boolean;
  hasSession: boolean;
  hasProject: boolean;
}

export function isMacPlatform(): boolean {
  if (typeof navigator === 'undefined') return false;
  const platform =
    (navigator as Navigator & { userAgentData?: { platform?: string } }).userAgentData?.platform ??
    navigator.platform ??
    navigator.userAgent ??
    '';
  return /mac|iphone|ipad|ipod/i.test(platform);
}

/**
 * Physical `KeyboardEvent.code` to canonical shortcut key mapping.
 */
export const EVENT_CODE_SHORTCUT_KEYS: Readonly<Record<string, string>> = {
  Backquote: '`',
  Backslash: '\\',
  BracketLeft: '[',
  BracketRight: ']',
  Comma: ',',
  Equal: '=',
  Minus: '-',
  Period: '.',
  Quote: "'",
  Semicolon: ';',
  Slash: '/',
  Space: 'space',
  Enter: 'enter',
  NumpadEnter: 'enter',
  Escape: 'escape',
  Tab: 'tab',
  Backspace: 'backspace',
  Delete: 'delete',
  ArrowUp: 'arrowup',
  ArrowDown: 'arrowdown',
  ArrowLeft: 'arrowleft',
  ArrowRight: 'arrowright',
  Digit0: '0',
  Digit1: '1',
  Digit2: '2',
  Digit3: '3',
  Digit4: '4',
  Digit5: '5',
  Digit6: '6',
  Digit7: '7',
  Digit8: '8',
  Digit9: '9',
};

// macOS Option+letter symbol normalization (e.g. Option+K -> "˚", Option+P -> "π")
const US_MAC_OPTION_GLYPH_LETTERS: ReadonlyMap<string, string> = new Map([
  ['å', 'a'],
  ['∫', 'b'],
  ['ç', 'c'],
  ['∂', 'd'],
  ['ƒ', 'f'],
  ['©', 'g'],
  ['˙', 'h'],
  ['∆', 'j'],
  ['˚', 'k'],
  ['¬', 'l'],
  ['µ', 'm'],
  ['ø', 'o'],
  ['π', 'p'],
  ['œ', 'q'],
  ['®', 'r'],
  ['ß', 's'],
  ['†', 't'],
  ['√', 'v'],
  ['∑', 'w'],
  ['≈', 'x'],
  ['¥', 'y'],
  ['Ω', 'z'],
]);

export interface ParsedChord {
  mod: boolean;
  ctrl: boolean;
  meta: boolean;
  alt: boolean;
  shift: boolean;
  key: string; // canonical lowercase key e.g. 'k', '/', 'arrowup', 'escape', '?'
}

function normalizeKeyToken(token: string): string {
  const low = token.trim().toLowerCase();
  if (low === 'esc') return 'escape';
  if (low === 'return') return 'enter';
  if (low === 'up') return 'arrowup';
  if (low === 'down') return 'arrowdown';
  if (low === 'left') return 'arrowleft';
  if (low === 'right') return 'arrowright';
  if (low === 'backquote' || low === 'backtick') return '`';
  if (low === 'backslash') return '\\';
  if (low === 'slash') return '/';
  if (low === 'comma') return ',';
  return low;
}

export function parseChord(chord: string): ParsedChord | null {
  const trimmed = chord.trim();
  if (!trimmed) return null;

  // Support single-character bare chords like '?' or '+'
  if (trimmed.length === 1) {
    return {
      mod: false,
      ctrl: false,
      meta: false,
      alt: false,
      shift: false,
      key: normalizeKeyToken(trimmed),
    };
  }

  const parts = trimmed.split('+').map((p) => p.trim()).filter(Boolean);
  if (parts.length === 0) return null;

  let mod = false;
  let ctrl = false;
  let meta = false;
  let alt = false;
  let shift = false;
  let key = '';

  for (let i = 0; i < parts.length; i += 1) {
    const raw = parts[i];
    const low = raw.toLowerCase();
    const isLast = i === parts.length - 1;
    if (!isLast) {
      if (low === 'mod' || low === 'cmdorctrl') {
        mod = true;
        continue;
      }
      if (low === 'ctrl' || low === 'control') {
        ctrl = true;
        continue;
      }
      if (low === 'meta' || low === 'cmd' || low === 'command') {
        meta = true;
        continue;
      }
      if (low === 'alt' || low === 'option' || low === 'opt') {
        alt = true;
        continue;
      }
      if (low === 'shift') {
        shift = true;
        continue;
      }
    }
    key = normalizeKeyToken(raw);
  }

  if (!key) return null;
  return { mod, ctrl, meta, alt, shift, key };
}

export function isBareChord(parsed: ParsedChord): boolean {
  return !parsed.mod && !parsed.ctrl && !parsed.meta && !parsed.alt;
}

/**
 * Resolves all canonical key tokens represented by a KeyboardEvent using physical
 * `event.code` first alongside layout `event.key` (supporting non-US layouts and jsdom).
 */
export function resolveEventKeys(event: KeyboardEvent, isMac: boolean): Set<string> {
  const rawKey = typeof event.key === 'string' ? event.key : '';
  const layoutKey = rawKey.toLowerCase() === 'esc' ? 'escape' : rawKey.toLowerCase();
  const keys = new Set<string>();
  if (layoutKey) keys.add(layoutKey);
  if (layoutKey === 'i\u0307') keys.add('i'); // Turkish dotted-I normalization

  // AltGr on Windows/Linux (Ctrl+Alt or AltGraph) emits printable text symbols; never match as shortcut.
  if (!isMac && (event.getModifierState?.('AltGraph') || (event.ctrlKey && event.altKey))) {
    return new Set();
  }

  const code = typeof event.code === 'string' ? event.code : '';
  const usOptionLetter = isMac && event.altKey ? US_MAC_OPTION_GLYPH_LETTERS.get(rawKey) : undefined;
  if (usOptionLetter && code === `Key${usOptionLetter.toUpperCase()}`) {
    keys.add(usOptionLetter);
  }

  const letterMatch = code.match(/^Key([A-Z])$/);
  if (letterMatch) {
    keys.add(letterMatch[1].toLowerCase());
  }

  const phys = EVENT_CODE_SHORTCUT_KEYS[code];
  if (phys) {
    keys.add(phys);
  }

  return keys;
}

// --- `when` expression AST parser & evaluator (T3 Code pattern) ---

export type WhenNode =
  | { type: 'id'; name: string }
  | { type: 'not'; node: WhenNode }
  | { type: 'and' | 'or'; left: WhenNode; right: WhenNode };

const whenCache = new Map<string, WhenNode | undefined>();

export function parseWhen(expr: string | undefined): WhenNode | undefined {
  if (!expr || !expr.trim()) return undefined;
  const cached = whenCache.get(expr);
  if (cached !== undefined || whenCache.has(expr)) return cached;

  const tokens = expr.match(/&&|\|\||!|\(|\)|[A-Za-z_][A-Za-z0-9_]*/g);
  if (!tokens || tokens.length === 0) {
    whenCache.set(expr, undefined);
    return undefined;
  }

  let pos = 0;
  const peek = () => tokens[pos];
  const consume = () => tokens[pos++];

  const parsePrimary = (): WhenNode | undefined => {
    const tok = peek();
    if (!tok) return undefined;
    if (tok === '!') {
      consume();
      const inner = parsePrimary();
      return inner ? { type: 'not', node: inner } : undefined;
    }
    if (tok === '(') {
      consume();
      const inner = parseOr();
      if (peek() === ')') consume();
      return inner;
    }
    if (/^[A-Za-z_][A-Za-z0-9_]*$/.test(tok)) {
      consume();
      return { type: 'id', name: tok };
    }
    return undefined;
  };

  const parseAnd = (): WhenNode | undefined => {
    let left = parsePrimary();
    while (left && peek() === '&&') {
      consume();
      const right = parsePrimary();
      if (!right) break;
      left = { type: 'and', left, right };
    }
    return left;
  };

  const parseOr = (): WhenNode | undefined => {
    let left = parseAnd();
    while (left && peek() === '||') {
      consume();
      const right = parseAnd();
      if (!right) break;
      left = { type: 'or', left, right };
    }
    return left;
  };

  const ast = parseOr();
  whenCache.set(expr, ast);
  return ast;
}

export function evaluateWhen(
  exprOrNode: string | WhenNode | undefined,
  ctx: Record<string, boolean>
): boolean {
  const node = typeof exprOrNode === 'string' ? parseWhen(exprOrNode) : exprOrNode;
  if (!node) return true;
  switch (node.type) {
    case 'id':
      if (node.name === 'true') return true;
      if (node.name === 'false') return false;
      return Boolean(ctx[node.name]);
    case 'not':
      return !evaluateWhen(node.node, ctx);
    case 'and':
      return evaluateWhen(node.left, ctx) && evaluateWhen(node.right, ctx);
    case 'or':
      return evaluateWhen(node.left, ctx) || evaluateWhen(node.right, ctx);
  }
}

/**
 * Detects whether an event target lives inside an editable field or xterm terminal.
 */
export function isTerminalTarget(target: EventTarget | null): boolean {
  if (!target || !(target instanceof HTMLElement)) return false;
  return Boolean(target.closest('.xterm'));
}

export function isEditableTarget(target: EventTarget | null): boolean {
  if (!target || !(target instanceof HTMLElement)) return false;
  const tag = target.tagName;
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return true;
  if (target.isContentEditable) return true;
  if (target.getAttribute('contenteditable') === '' || target.getAttribute('contenteditable') === 'true') {
    return true;
  }
  if (target.getAttribute('role') === 'textbox') return true;
  if (target.closest('input, textarea, select, [contenteditable="true"], [contenteditable=""], .xterm')) {
    return true;
  }
  return false;
}

export function isShortcutRecorderActive(target: EventTarget | null): boolean {
  if (!target || !(target instanceof HTMLElement)) return false;
  return Boolean(target.closest('[data-shortcut-recorder-active]'));
}

/**
 * Checks whether a single chord matches a KeyboardEvent.
 */
export function matchesChord(
  event: KeyboardEvent,
  chord: string,
  isMac = isMacPlatform()
): boolean {
  if (event.defaultPrevented || isImeComposing(event)) return false;
  if (isShortcutRecorderActive(event.target)) return false;

  const parsed = parseChord(chord);
  if (!parsed) return false;

  // Bare keys (e.g. '?') must never hijack typing in inputs/textareas/xterm
  if (isBareChord(parsed) && parsed.key !== 'escape' && isEditableTarget(event.target)) {
    return false;
  }

  // AltGr guard on Windows/Linux
  if (!isMac && (event.getModifierState?.('AltGraph') || (event.ctrlKey && event.altKey))) {
    return false;
  }

  const expectCtrl = parsed.ctrl || (!isMac && parsed.mod);
  const expectMeta = parsed.meta || (isMac && parsed.mod);
  const expectAlt = parsed.alt;

  if (event.ctrlKey !== expectCtrl) return false;
  if (event.metaKey !== expectMeta) return false;
  if (event.altKey !== expectAlt) return false;

  // Punctuation like '?' requires Shift on US keyboards even though chord is bare '?'
  const isShiftedPunctuation = parsed.key === '?' && isBareChord(parsed);
  if (!isShiftedPunctuation && event.shiftKey !== parsed.shift) {
    return false;
  }

  const keys = resolveEventKeys(event, isMac);
  if (isShiftedPunctuation) {
    return keys.has('?') || (event.shiftKey && keys.has('/'));
  }

  return keys.has(parsed.key);
}

/**
 * Central shortcut registry. Single source of truth for both global dispatch
 * and `ShortcutCheatsheetModal`.
 */
export const SHORTCUTS: readonly ShortcutDescriptor[] = [
  // Navigation
  {
    id: 'palette.open',
    category: 'navigation',
    chord: 'Mod+K',
    when: 'true',
    label: 'Command Palette',
    labelZh: '命令面板',
    description: 'Search commands, threads, workspaces, and files',
    descriptionZh: '搜索命令、对话、工作区与文件',
  },
  {
    id: 'palette.quickOpen',
    category: 'navigation',
    chord: 'Mod+P',
    when: 'true',
    label: 'Quick Open File',
    labelZh: '快速打开文件',
    description: 'Fuzzy-find and preview any file in the active workspace',
    descriptionZh: '模糊查找并预览当前工作区中的任意文件',
  },
  {
    id: 'conversation.find',
    category: 'navigation',
    chord: 'Mod+F',
    when: 'hasActiveSession && noModal',
    label: 'Find in Conversation',
    labelZh: '在当前对话中查找',
    description: 'Search messages and tool output inside the active thread',
    descriptionZh: '搜索当前对话中的消息正文与工具输出',
  },
  {
    id: 'sidebar.toggle',
    category: 'navigation',
    chord: 'Mod+B',
    when: 'noModal',
    label: 'Toggle Sidebar',
    labelZh: '折叠 / 展开侧边栏',
    description: 'Show or hide the threads & workspaces sidebar',
    descriptionZh: '显示或隐藏左侧对话与工作区栏',
  },
  {
    id: 'sidebar.filter',
    category: 'navigation',
    chord: 'Mod+Shift+F',
    when: 'noModal',
    label: 'Filter Sidebar Threads',
    labelZh: '筛选侧边栏对话',
    description: 'Focus the thread filter search input in the sidebar',
    descriptionZh: '聚焦侧边栏的对话搜索筛选框',
  },
  {
    id: 'composer.focus',
    category: 'navigation',
    chord: 'Mod+L',
    when: 'noModal && !terminalFocus',
    label: 'Focus Composer',
    labelZh: '聚焦提示词输入框',
    description: 'Jump cursor straight into the prompt composer',
    descriptionZh: '将光标快速定位到提示词输入框',
  },
  {
    id: 'session.next',
    category: 'navigation',
    chord: 'Alt+ArrowDown',
    when: 'noModal && notTyping',
    label: 'Next Thread',
    labelZh: '切换到下一个对话',
    description: 'Select the next visible thread in the current machine',
    descriptionZh: '选中当前设备下的下一条可见对话',
  },
  {
    id: 'session.prev',
    category: 'navigation',
    chord: 'Alt+ArrowUp',
    when: 'noModal && notTyping',
    label: 'Previous Thread',
    labelZh: '切换到上一个对话',
    description: 'Select the previous visible thread in the current machine',
    descriptionZh: '选中当前设备下的上一条可见对话',
  },
  {
    id: 'session.jumpRange',
    category: 'navigation',
    chord: 'Alt+1–9',
    label: 'Jump to Threads 1–9',
    labelZh: '快速切换前 9 个对话',
    description: 'Hold Alt for 200ms to preview badges, press Alt+1..9 to switch',
    descriptionZh: '长按 Alt 200ms 预览序号，按 Alt+1–9 快速切换',
    displayOnly: true,
  },
  {
    id: 'settings.open',
    category: 'navigation',
    chord: 'Mod+,',
    when: 'noModal',
    label: 'Open Settings',
    labelZh: '打开设置与代理',
    description: 'Open appearance, proxy, and bridge preferences',
    descriptionZh: '打开外观主题、Proxy 与 Bridge 偏好设置',
  },
  {
    id: 'shortcuts.open',
    category: 'navigation',
    chord: 'Mod+/',
    altChords: ['?'],
    when: 'true',
    label: 'Keyboard Shortcuts',
    labelZh: '快捷键速查表',
    description: 'Show or hide this keyboard shortcuts cheatsheet',
    descriptionZh: '显示或隐藏快捷键速查表',
  },

  // Session
  {
    id: 'session.new',
    category: 'session',
    chord: 'Mod+N',
    when: 'noModal',
    label: 'New Thread',
    labelZh: '新建对话',
    description: 'Start a fresh draft thread in the active workspace',
    descriptionZh: '在当前工作区创建一条新草稿对话',
  },
  {
    id: 'modal.close',
    category: 'session',
    chord: 'Escape',
    when: 'modalOpen',
    label: 'Close Active Dialog',
    labelZh: '关闭当前弹窗',
    description: 'Dismiss the currently open modal or palette',
    descriptionZh: '关闭当前打开的弹窗或命令面板',
  },

  // Inspector & Terminal
  {
    id: 'terminal.toggle',
    category: 'inspector',
    chord: 'Mod+`',
    altChords: ['Mod+J'],
    when: 'noModal',
    label: 'Toggle Terminal Drawer',
    labelZh: '切换交互式终端',
    description: 'Show or hide the ConPTY terminal without closing running shells',
    descriptionZh: '显示或隐藏 ConPTY Terminal，不会关闭正在运行的会话',
  },
  {
    id: 'inspector.toggle',
    category: 'inspector',
    chord: 'Mod+\\',
    when: 'noModal',
    label: 'Toggle Right Inspector',
    labelZh: '切换右侧检查器',
    description: 'Show or hide the Diff / Files & Git / Swarm inspector pane',
    descriptionZh: '显示或隐藏 Diff / 文件与 Git / Swarm 面板',
  },
  {
    id: 'inspector.diff',
    category: 'inspector',
    chord: 'Mod+Shift+D',
    when: 'noModal',
    label: 'Diff Inspector',
    labelZh: '打开 Diff 变更视图',
    description: 'Open or switch the inspector pane to Git Diff',
    descriptionZh: '打开或切换到 Git Diff 视图',
  },
  {
    id: 'inspector.files',
    category: 'inspector',
    chord: 'Mod+Shift+E',
    when: 'noModal',
    label: 'Files Inspector',
    labelZh: '打开工作区文件视图',
    description: 'Open or switch the inspector pane to Workspace Files',
    descriptionZh: '打开或切换到工作区文件视图',
  },
  {
    id: 'inspector.git',
    category: 'inspector',
    chord: 'Mod+Shift+G',
    when: 'noModal',
    label: 'Git History & Status',
    labelZh: '打开 Git 状态与历史',
    description: 'Open the Files & Git inspector tab',
    descriptionZh: '打开文件与 Git 状态及提交历史标签页',
  },
  {
    id: 'inspector.swarm',
    category: 'inspector',
    chord: 'Mod+Shift+S',
    when: 'noModal',
    label: 'Swarm & Subagents',
    labelZh: '打开 Swarm 协作面板',
    description: 'Open or switch the inspector pane to Swarm activity',
    descriptionZh: '打开或切换到 Swarm 协作与子代理面板',
  },

  // Composer (display-only documentation rendered in ShortcutCheatsheetModal)
  {
    id: 'composer.send',
    category: 'composer',
    chord: 'Enter',
    label: 'Send or Steer Prompt',
    labelZh: '发送 / 实时引导',
    description: 'Send a prompt, or steer an active running turn',
    descriptionZh: '发送提示词，或在生成过程中实时引导当前轮次',
    displayOnly: true,
  },
  {
    id: 'composer.newline',
    category: 'composer',
    chord: 'Shift+Enter',
    label: 'Insert Newline',
    labelZh: '输入框内换行',
    description: 'Add a line break without submitting',
    descriptionZh: '插入换行符而不发送',
    displayOnly: true,
  },
  {
    id: 'composer.queue',
    category: 'composer',
    chord: 'Alt+Enter',
    label: 'Queue Follow-up Prompt',
    labelZh: '加入待发送队列',
    description: 'Append prompt to the queued runs tray while busy',
    descriptionZh: '在忙碌时将后续消息排入待发送队列',
    displayOnly: true,
  },
  {
    id: 'composer.editQueued',
    category: 'composer',
    chord: 'Alt+ArrowUp',
    label: 'Edit Latest Queued Prompt',
    labelZh: '编辑最近一条队列消息',
    description: 'When composer is empty, pull the latest queued prompt back to edit',
    descriptionZh: '输入框为空时，拉回最近一条排队消息继续编辑',
    displayOnly: true,
  },
  {
    id: 'composer.stop',
    category: 'composer',
    chord: 'Escape Escape',
    label: 'Stop Active Turn',
    labelZh: '双击 Esc 停止生成',
    description: 'Press Escape twice within 1.5s to cancel a running response',
    descriptionZh: '1.5 秒内连续按两次 Esc 停止当前响应',
    displayOnly: true,
  },
  {
    id: 'composer.mention',
    category: 'composer',
    chord: '@',
    label: 'Mention Workspace File',
    labelZh: '引用工作区文件',
    description: 'Search and attach a relative file path reference in the composer',
    descriptionZh: '搜索并在输入框中插入相对文件路径引用',
    displayOnly: true,
  },
  {
    id: 'composer.slash',
    category: 'composer',
    chord: '/',
    label: 'Slash Command Menu',
    labelZh: '斜杠命令菜单',
    description: 'Open /btw, /compact, and official agy slash commands',
    descriptionZh: '打开 /btw、/compact 与官方 agy 斜杠命令菜单',
    displayOnly: true,
  },
];

export const SHORTCUT_BY_ID: Readonly<Record<ShortcutId, ShortcutDescriptor>> = Object.fromEntries(
  SHORTCUTS.map((s) => [s.id, s])
) as Record<ShortcutId, ShortcutDescriptor>;

/**
 * Finds the first active (non-displayOnly) shortcut matching `event` and `ctx`.
 */
export function matchKeybinding(
  event: KeyboardEvent,
  ctx: KeybindingContext,
  shortcuts: readonly ShortcutDescriptor[] = SHORTCUTS,
  isMac = isMacPlatform()
): ShortcutDescriptor | null {
  if (event.defaultPrevented || isImeComposing(event)) return null;
  if (isShortcutRecorderActive(event.target)) return null;

  const ctxRecord: Record<string, boolean> = {
    noModal: ctx.noModal,
    modalOpen: ctx.modalOpen,
    notTyping: ctx.notTyping,
    terminalFocus: ctx.terminalFocus,
    hasSession: ctx.hasSession,
    hasActiveSession: ctx.hasSession,
    hasProject: ctx.hasProject,
  };

  for (const desc of shortcuts) {
    if (desc.displayOnly) continue;
    if (!evaluateWhen(desc.when, ctxRecord)) continue;

    const candidates = desc.altChords ? [desc.chord, ...desc.altChords] : [desc.chord];
    for (const chord of candidates) {
      // Bare '?' alias for shortcuts.open should only fire when no modal is open & not typing
      if (chord === '?' && (!ctx.noModal || !ctx.notTyping)) continue;
      if (matchesChord(event, chord, isMac)) {
        return desc;
      }
    }
  }
  return null;
}

const DISPLAY_KEY_MAP_MAC: Record<string, string> = {
  mod: '⌘',
  meta: '⌘',
  cmd: '⌘',
  ctrl: '⌃',
  alt: '⌥',
  shift: '⇧',
  enter: '↵',
  escape: 'Esc',
  arrowup: '↑',
  arrowdown: '↓',
  arrowleft: '←',
  arrowright: '→',
  backspace: '⌫',
  tab: '⇥',
  space: 'Space',
};

const DISPLAY_KEY_MAP_WIN: Record<string, string> = {
  mod: 'Ctrl',
  meta: 'Win',
  cmd: 'Win',
  ctrl: 'Ctrl',
  alt: 'Alt',
  shift: 'Shift',
  enter: 'Enter',
  escape: 'Esc',
  arrowup: '↑',
  arrowdown: '↓',
  arrowleft: '←',
  arrowright: '→',
  backspace: 'Backspace',
  tab: 'Tab',
  space: 'Space',
};

/**
 * Splits a chord string (including multi-tap chords like `"Escape Escape"`) into
 * platform-formatted keycap tokens for `<kbd>` rendering.
 */
export function formatChordTokens(chord: string, isMac = isMacPlatform()): string[] {
  const trimmed = chord.trim();
  if (!trimmed) return [];
  if (trimmed.length === 1) return [trimmed.toUpperCase()];

  const map = isMac ? DISPLAY_KEY_MAP_MAC : DISPLAY_KEY_MAP_WIN;
  const sequence = trimmed.split(/\s+/);
  const out: string[] = [];

  for (const step of sequence) {
    if (step.length === 1) {
      out.push(step.toUpperCase());
      continue;
    }
    const parts = step.split('+').filter(Boolean);
    for (const part of parts) {
      const low = part.toLowerCase();
      if (map[low]) {
        out.push(map[low]);
      } else if (part.length === 1) {
        out.push(part.toUpperCase());
      } else {
        out.push(part);
      }
    }
  }
  return out;
}

/**
 * Formats a chord string into a compact platform label (`⌘K` on macOS, `Ctrl K` on Windows/Linux).
 */
export function formatChord(chord: string, isMac = isMacPlatform()): string {
  const tokens = formatChordTokens(chord, isMac);
  if (tokens.length === 0) return '';
  if (isMac) {
    // Join Mac modifier glyphs tightly with the key (e.g. ⇧⌘D), keep spaces for sequences like "Esc Esc"
    if (chord.includes(' ')) return tokens.join(' ');
    return tokens.join('');
  }
  return tokens.join(' ');
}

/**
 * Matches physical `Alt+Digit1`..`Alt+Digit9` quick-jump chords (1-based index `1..9`),
 * respecting `noModal`, `.xterm`, IME composition, AltGr, and `defaultPrevented`.
 */
export function matchAltDigitJump(
  event: KeyboardEvent,
  ctx: KeybindingContext,
  isMac = isMacPlatform()
): number | null {
  if (event.defaultPrevented || isImeComposing(event)) return null;
  if (isShortcutRecorderActive(event.target)) return null;
  if (!ctx.noModal || ctx.terminalFocus) return null;

  // Reject AltGr (Ctrl+Alt / AltGraph on Windows/Linux) and any extra modifiers
  if (!isMac && (event.getModifierState?.('AltGraph') || event.ctrlKey)) return null;
  if (!event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return null;

  const code = typeof event.code === 'string' ? event.code : '';
  const match = code.match(/^Digit([1-9])$/);
  if (match) {
    return Number(match[1]);
  }
  return null;
}

export type ShortcutHandlers = Partial<Record<ShortcutId, (event: KeyboardEvent) => void>>;

/**
 * Registers a single global `keydown` listener backed by `SHORTCUTS` and `matchKeybinding`.
 */
export function useKeybindings(
  handlers: ShortcutHandlers,
  getContext: (event: KeyboardEvent) => KeybindingContext,
  isMac = isMacPlatform()
): void {
  const handlersRef = useRef(handlers);
  handlersRef.current = handlers;

  const getContextRef = useRef(getContext);
  getContextRef.current = getContext;

  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.defaultPrevented) return;
      const ctx = getContextRef.current(event);
      const matched = matchKeybinding(event, ctx, SHORTCUTS, isMac);
      if (!matched) return;
      const handler = handlersRef.current[matched.id];
      if (!handler) return;
      event.preventDefault();
      event.stopPropagation();
      handler(event);
    };

    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [isMac]);
}
