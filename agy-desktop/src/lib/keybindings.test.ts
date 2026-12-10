import { describe, expect, it } from 'vitest';
import {
  evaluateWhen,
  formatChord,
  formatChordTokens,
  isEditableTarget,
  isImeComposing,
  matchAltDigitJump,
  matchesChord,
  matchKeybinding,
  type KeybindingContext,
} from './keybindings';

function makeKeyEvent(
  init: KeyboardEventInit & { keyCode?: number; target?: EventTarget | null; altGraph?: boolean }
): KeyboardEvent {
  const ev = new KeyboardEvent('keydown', {
    key: init.key ?? '',
    code: init.code ?? '',
    ctrlKey: init.ctrlKey ?? false,
    metaKey: init.metaKey ?? false,
    altKey: init.altKey ?? false,
    shiftKey: init.shiftKey ?? false,
    isComposing: init.isComposing ?? false,
    cancelable: true,
    bubbles: true,
  });
  if (init.keyCode !== undefined) {
    Object.defineProperty(ev, 'keyCode', { value: init.keyCode });
  }
  if (init.target !== undefined) {
    Object.defineProperty(ev, 'target', { value: init.target });
  }
  if (init.altGraph) {
    Object.defineProperty(ev, 'getModifierState', {
      value: (mod: string) => mod === 'AltGraph',
    });
  }
  return ev;
}

const DEFAULT_CTX: KeybindingContext = {
  noModal: true,
  modalOpen: false,
  notTyping: true,
  terminalFocus: false,
  hasSession: true,
  hasProject: true,
};

describe('keybindings registry & matcher', () => {
  it('matches physical event.code across layouts and resolves Mod per platform', () => {
    // Non-US layout where `event.key` is Cyrillic/symbol, but physical `event.code` is KeyK
    const winEv = makeKeyEvent({ key: 'л', code: 'KeyK', ctrlKey: true });
    expect(matchesChord(winEv, 'Mod+K', false)).toBe(true);
    expect(matchesChord(winEv, 'Mod+K', true)).toBe(false);

    const macEv = makeKeyEvent({ key: 'k', code: 'KeyK', metaKey: true });
    expect(matchesChord(macEv, 'Mod+K', true)).toBe(true);
    expect(matchesChord(macEv, 'Mod+K', false)).toBe(false);

    // Physical Backquote & Shift+D
    const termEv = makeKeyEvent({ key: '·', code: 'Backquote', ctrlKey: true });
    expect(matchKeybinding(termEv, DEFAULT_CTX, undefined, false)?.id).toBe('terminal.toggle');

    const diffEv = makeKeyEvent({ key: 'D', code: 'KeyD', ctrlKey: true, shiftKey: true });
    expect(matchKeybinding(diffEv, DEFAULT_CTX, undefined, false)?.id).toBe('inspector.diff');

    // Alt+J alias for terminal toggle
    const termJ = makeKeyEvent({ key: 'j', code: 'KeyJ', ctrlKey: true });
    expect(matchKeybinding(termJ, DEFAULT_CTX, undefined, false)?.id).toBe('terminal.toggle');
  });

  it('suppresses IME composition events (isComposing, key=Process, keyCode=229)', () => {
    const composing = makeKeyEvent({ key: 'k', code: 'KeyK', ctrlKey: true, isComposing: true });
    const processKey = makeKeyEvent({ key: 'Process', code: 'KeyK', ctrlKey: true });
    const keyCode229 = makeKeyEvent({ key: 'k', code: 'KeyK', ctrlKey: true, keyCode: 229 });

    expect(isImeComposing(composing)).toBe(true);
    expect(isImeComposing(processKey)).toBe(true);
    expect(isImeComposing(keyCode229)).toBe(true);

    expect(matchKeybinding(composing, DEFAULT_CTX, undefined, false)).toBeNull();
    expect(matchKeybinding(processKey, DEFAULT_CTX, undefined, false)).toBeNull();
    expect(matchKeybinding(keyCode229, DEFAULT_CTX, undefined, false)).toBeNull();
  });

  it('suppresses AltGr combinations on Windows/Linux without breaking Alt+Arrow', () => {
    const altGrCtrlAlt = makeKeyEvent({
      key: '@',
      code: 'KeyQ',
      ctrlKey: true,
      altKey: true,
    });
    expect(matchesChord(altGrCtrlAlt, 'Mod+Q', false)).toBe(false);

    const altGrState = makeKeyEvent({
      key: '€',
      code: 'KeyE',
      ctrlKey: true,
      altGraph: true,
    });
    expect(matchesChord(altGrState, 'Mod+E', false)).toBe(false);

    // Regular Alt+ArrowDown (without Ctrl) still switches thread when not typing
    const nextThread = makeKeyEvent({ key: 'ArrowDown', code: 'ArrowDown', altKey: true });
    expect(matchKeybinding(nextThread, DEFAULT_CTX, undefined, false)?.id).toBe('session.next');
  });

  it('ignores bare "?" and notTyping shortcuts inside input, textarea, contenteditable, and .xterm', () => {
    const input = document.createElement('input');
    const textarea = document.createElement('textarea');
    const editable = document.createElement('div');
    editable.setAttribute('contenteditable', 'true');
    const xterm = document.createElement('div');
    xterm.className = 'xterm';
    const xtermInner = document.createElement('textarea');
    xterm.appendChild(xtermInner);

    expect(isEditableTarget(input)).toBe(true);
    expect(isEditableTarget(textarea)).toBe(true);
    expect(isEditableTarget(editable)).toBe(true);
    expect(isEditableTarget(xtermInner)).toBe(true);

    // Bare '?' works outside editable fields
    const helpOutside = makeKeyEvent({ key: '?', code: 'Slash', shiftKey: true, target: document.body });
    expect(matchKeybinding(helpOutside, DEFAULT_CTX, undefined, false)?.id).toBe('shortcuts.open');

    // Bare '?' suppressed inside input/textarea/xterm
    const helpInInput = makeKeyEvent({ key: '?', code: 'Slash', shiftKey: true, target: input });
    expect(
      matchKeybinding(helpInInput, { ...DEFAULT_CTX, notTyping: false }, undefined, false)
    ).toBeNull();

    // Alt+ArrowUp suppressed when typing (so composer can use Alt+ArrowUp to edit latest queued prompt)
    const altUpInComposer = makeKeyEvent({
      key: 'ArrowUp',
      code: 'ArrowUp',
      altKey: true,
      target: textarea,
    });
    expect(
      matchKeybinding(altUpInComposer, { ...DEFAULT_CTX, notTyping: false }, undefined, false)
    ).toBeNull();

    // Mod+L suppressed when terminal has focus (so Ctrl+L clears terminal)
    const ctrlLInTerm = makeKeyEvent({
      key: 'l',
      code: 'KeyL',
      ctrlKey: true,
      target: xtermInner,
    });
    expect(
      matchKeybinding(
        ctrlLInTerm,
        { ...DEFAULT_CTX, notTyping: false, terminalFocus: true },
        undefined,
        false
      )
    ).toBeNull();
  });

  it('evaluates compound when predicates accurately', () => {
    expect(evaluateWhen('noModal && !terminalFocus', { noModal: true, terminalFocus: false })).toBe(
      true
    );
    expect(evaluateWhen('noModal && !terminalFocus', { noModal: true, terminalFocus: true })).toBe(
      false
    );
    expect(evaluateWhen('(hasSession || hasProject) && noModal', { hasSession: false, hasProject: true, noModal: true })).toBe(
      true
    );
    expect(evaluateWhen('modalOpen', { modalOpen: true })).toBe(true);
    expect(evaluateWhen('modalOpen', { modalOpen: false })).toBe(false);
  });

  it('formats platform keycaps cleanly for macOS vs Windows/Linux', () => {
    expect(formatChord('Mod+K', true)).toBe('⌘K');
    expect(formatChord('Mod+K', false)).toBe('Ctrl K');

    expect(formatChordTokens('Mod+Shift+D', true)).toEqual(['⌘', '⇧', 'D']);
    expect(formatChordTokens('Mod+Shift+D', false)).toEqual(['Ctrl', 'Shift', 'D']);

    expect(formatChord('Alt+ArrowUp', true)).toBe('⌥↑');
    expect(formatChord('Alt+ArrowUp', false)).toBe('Alt ↑');

    expect(formatChord('Escape Escape', true)).toBe('Esc Esc');
    expect(formatChord('Escape Escape', false)).toBe('Esc Esc');
  });

  it('skips already defaultPrevented events and matches Mod+F only when a session is active with no modal', () => {
    const prevented = makeKeyEvent({ key: 'ArrowUp', code: 'ArrowUp', altKey: true });
    prevented.preventDefault();
    expect(matchKeybinding(prevented, DEFAULT_CTX, undefined, false)).toBeNull();

    const findActive = makeKeyEvent({ key: 'f', code: 'KeyF', ctrlKey: true });
    expect(matchKeybinding(findActive, DEFAULT_CTX, undefined, false)?.id).toBe('conversation.find');

    const findDraft = makeKeyEvent({ key: 'f', code: 'KeyF', ctrlKey: true });
    expect(
      matchKeybinding(findDraft, { ...DEFAULT_CTX, hasSession: false }, undefined, false)
    ).toBeNull();

    const findInModal = makeKeyEvent({ key: 'f', code: 'KeyF', ctrlKey: true });
    expect(
      matchKeybinding(
        findInModal,
        { ...DEFAULT_CTX, noModal: false, modalOpen: true },
        undefined,
        false
      )
    ).toBeNull();
  });

  it('matches physical Alt+Digit1..9 via matchAltDigitJump while blocking xterm, modals, AltGr, and IME', () => {
    const alt1 = makeKeyEvent({ key: '1', code: 'Digit1', altKey: true });
    const alt9 = makeKeyEvent({ key: '9', code: 'Digit9', altKey: true });
    const alt0 = makeKeyEvent({ key: '0', code: 'Digit0', altKey: true });
    const altGr = makeKeyEvent({ key: '1', code: 'Digit1', altKey: true, ctrlKey: true });
    const ime = makeKeyEvent({ key: 'Process', code: 'Digit2', altKey: true, isComposing: true });

    expect(matchAltDigitJump(alt1, DEFAULT_CTX, false)).toBe(1);
    expect(matchAltDigitJump(alt9, DEFAULT_CTX, false)).toBe(9);
    expect(matchAltDigitJump(alt0, DEFAULT_CTX, false)).toBeNull();
    expect(matchAltDigitJump(altGr, DEFAULT_CTX, false)).toBeNull();
    expect(matchAltDigitJump(ime, DEFAULT_CTX, false)).toBeNull();
    expect(matchAltDigitJump(alt1, { ...DEFAULT_CTX, terminalFocus: true }, false)).toBeNull();
    expect(matchAltDigitJump(alt1, { ...DEFAULT_CTX, noModal: false, modalOpen: true }, false)).toBeNull();
  });
});
