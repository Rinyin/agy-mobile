import { lazy, Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ChatCanvas } from './components/ChatCanvas';
import type { PaletteMode } from './components/modals/CommandPalette';
import { ResizeHandle } from './components/ResizeHandle';
import { Sidebar } from './components/Sidebar';
import { Titlebar } from './components/Titlebar';
import { ToastHost } from './components/ToastHost';
import {
  isEditableTarget,
  isImeComposing,
  isTerminalTarget,
  matchAltDigitJump,
  useKeybindings,
  type KeybindingContext,
  type ShortcutHandlers,
} from './lib/keybindings';
import { collectChildSessionIds } from './state/childSessions';
import { PROJECT_FILTER_ALL, PROJECT_FILTER_NONE, useAppStore } from './state/useAppStore';

export const THREAD_JUMP_HINT_SHOW_DELAY_MS = 200;

// Code-split heavy on-demand panels and modals so initial startup chunk stays lean
const TerminalDrawer = lazy(() =>
  import('./components/TerminalDrawer').then((m) => ({ default: m.TerminalDrawer }))
);
const RightPane = lazy(() =>
  import('./components/RightPane').then((m) => ({ default: m.RightPane }))
);
const EcosystemModal = lazy(() =>
  import('./components/modals/EcosystemModal').then((m) => ({ default: m.EcosystemModal }))
);
const QuotaModal = lazy(() =>
  import('./components/modals/QuotaModal').then((m) => ({ default: m.QuotaModal }))
);
const SettingsModal = lazy(() =>
  import('./components/modals/SettingsModal').then((m) => ({ default: m.SettingsModal }))
);
const AddRemoteServerModal = lazy(() =>
  import('./components/modals/ServerModals').then((m) => ({ default: m.AddRemoteServerModal }))
);
const NewSessionModal = lazy(() =>
  import('./components/modals/ServerModals').then((m) => ({ default: m.NewSessionModal }))
);
const PairingQrModal = lazy(() =>
  import('./components/modals/ServerModals').then((m) => ({ default: m.PairingQrModal }))
);
const AttachmentPreviewModal = lazy(() =>
  import('./components/modals/AttachmentPreviewModal').then((m) => ({
    default: m.AttachmentPreviewModal,
  }))
);
const CommandPalette = lazy(() =>
  import('./components/modals/CommandPalette').then((m) => ({
    default: m.CommandPalette,
  }))
);
const ShortcutCheatsheetModal = lazy(() =>
  import('./components/modals/ShortcutCheatsheetModal').then((m) => ({
    default: m.ShortcutCheatsheetModal,
  }))
);

export function App() {
  const initialize = useAppStore((s) => s.initialize);
  const activeModal = useAppStore((s) => s.activeModal);
  const previewAttachment = useAppStore((s) => s.previewAttachment);
  const sidebarCollapsed = useAppStore((s) => s.sidebarCollapsed);
  const rightPaneOpen = useAppStore((s) => s.rightPaneOpen);
  const terminalOpen = useAppStore((s) => s.terminalOpen);
  const setSidebarWidth = useAppStore((s) => s.setSidebarWidth);
  const setRightPaneWidth = useAppStore((s) => s.setRightPaneWidth);
  const setTerminalHeight = useAppStore((s) => s.setTerminalHeight);
  const focusComposer = useAppStore((s) => s.focusComposer);

  const [paletteInitialMode, setPaletteInitialMode] = useState<PaletteMode>('all');
  // Lazy-mount TerminalDrawer on first open, then keep alive via CSS hidden so ConPTY shells persist
  const [terminalMounted, setTerminalMounted] = useState(terminalOpen);
  const [altHoldVisible, setAltHoldVisible] = useState(false);
  const altHoldTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const visibleJumpIdsRef = useRef<string[]>([]);

  const handleVisibleJumpIdsChange = useCallback((ids: string[]) => {
    visibleJumpIdsRef.current = ids;
  }, []);

  useEffect(() => {
    void initialize();
  }, [initialize]);

  useEffect(() => {
    if (terminalOpen) {
      setTerminalMounted(true);
    }
  }, [terminalOpen]);

  useEffect(() => {
    if (activeModal !== 'command-palette') {
      setPaletteInitialMode('all');
    }
  }, [activeModal]);

  const focusSidebarFilter = useCallback(() => {
    const state = useAppStore.getState();
    if (state.sidebarCollapsed) {
      state.setSidebarCollapsed(false);
    }
    const queryFilterInput = () =>
      document.querySelector<HTMLInputElement>(
        'input[data-testid="sidebar-search-input"], input[data-sidebar-filter="true"]'
      );
    requestAnimationFrame(() => {
      const input = queryFilterInput();
      if (input) {
        input.focus();
        input.select();
        return;
      }
      const trigger = document.querySelector<HTMLButtonElement>(
        'button[data-testid="sidebar-search-trigger"]'
      );
      if (trigger) {
        trigger.click();
        requestAnimationFrame(() => {
          queryFilterInput()?.focus();
        });
      }
    });
  }, []);

  const switchVisibleSession = useCallback((delta: 1 | -1) => {
    const state = useAppStore.getState();
    const serverId = state.activeServerId;
    const all = state.sessionsByServer[serverId] ?? [];
    if (all.length === 0) return;

    const childIds = collectChildSessionIds(
      serverId,
      all,
      state.activityBySession,
      state.childSessionRegistry
    );

    const visible = all.filter((sess) => !childIds.has(sess.session_id) && !sess.archived);
    if (visible.length === 0) return;

    const filter = state.selectedProjectFilter;
    const scoped =
      filter && filter !== PROJECT_FILTER_ALL
        ? visible.filter((sess) =>
            filter === PROJECT_FILTER_NONE ? !sess.project_id : sess.project_id === filter
          )
        : visible;

    const pool = scoped.length > 0 ? scoped : visible;
    const curIdx = pool.findIndex((s) => s.session_id === state.activeSessionId);
    const nextIdx =
      curIdx === -1
        ? delta > 0
          ? 0
          : pool.length - 1
        : (curIdx + delta + pool.length) % pool.length;

    const target = pool[nextIdx];
    if (target && target.session_id !== state.activeSessionId) {
      void state.selectSession(serverId, target.session_id);
    }
  }, []);

  const openShortcuts = useCallback(() => {
    useAppStore.getState().setActiveModal('shortcuts');
  }, []);

  const getKeybindingContext = useCallback((event: KeyboardEvent): KeybindingContext => {
    const state = useAppStore.getState();
    const hasDomDialog =
      typeof document !== 'undefined' &&
      Boolean(document.querySelector('[role="dialog"], [role="alertdialog"]'));
    const modalOpen =
      state.activeModal !== null || state.previewAttachment !== null || hasDomDialog;
    const terminalFocus = isTerminalTarget(event.target);
    const editable = isEditableTarget(event.target);
    const projects = state.projectsByServer[state.activeServerId] ?? [];
    return {
      noModal: !modalOpen,
      modalOpen,
      notTyping: !editable,
      terminalFocus,
      hasSession: state.activeSessionId !== null,
      hasProject: projects.length > 0,
    };
  }, []);

  const shortcutHandlers = useMemo<ShortcutHandlers>(
    () => ({
      'palette.open': () => {
        const state = useAppStore.getState();
        if (state.activeModal === 'command-palette' && paletteInitialMode === 'all') {
          state.setActiveModal(null);
        } else {
          setPaletteInitialMode('all');
          state.setActiveModal('command-palette');
        }
      },
      'palette.quickOpen': () => {
        const state = useAppStore.getState();
        if (state.activeModal === 'command-palette' && paletteInitialMode === 'files') {
          state.setActiveModal(null);
        } else {
          setPaletteInitialMode('files');
          state.setActiveModal('command-palette');
        }
      },
      'conversation.find': () => {
        window.dispatchEvent(new CustomEvent('tern:open-find'));
      },
      'shortcuts.open': () => {
        const state = useAppStore.getState();
        state.setActiveModal(state.activeModal === 'shortcuts' ? null : 'shortcuts');
      },
      'session.new': () => {
        useAppStore.getState().startNewDraft();
      },
      'sidebar.toggle': () => {
        const state = useAppStore.getState();
        state.setSidebarCollapsed(!state.sidebarCollapsed);
      },
      'sidebar.filter': () => {
        focusSidebarFilter();
      },
      'composer.focus': () => {
        focusComposer();
      },
      'session.next': () => {
        switchVisibleSession(1);
      },
      'session.prev': () => {
        switchVisibleSession(-1);
      },
      'terminal.toggle': () => {
        const state = useAppStore.getState();
        state.setTerminalOpen(!state.terminalOpen);
      },
      'inspector.toggle': () => {
        const state = useAppStore.getState();
        state.setRightPaneOpen(!state.rightPaneOpen);
      },
      'inspector.diff': () => {
        const state = useAppStore.getState();
        if (state.rightPaneOpen && state.rightPaneTab === 'diff') {
          state.setRightPaneOpen(false);
        } else {
          state.setRightPaneTab('diff');
        }
      },
      'inspector.files': () => {
        const state = useAppStore.getState();
        if (
          state.rightPaneOpen &&
          state.rightPaneTab === 'files' &&
          state.rightPaneFilesSubTab === 'files'
        ) {
          state.setRightPaneOpen(false);
        } else {
          state.setRightPaneFilesSubTab('files', { openPane: true });
        }
      },
      'inspector.git': () => {
        const state = useAppStore.getState();
        if (
          state.rightPaneOpen &&
          state.rightPaneTab === 'files' &&
          state.rightPaneFilesSubTab === 'git'
        ) {
          state.setRightPaneOpen(false);
        } else {
          state.setRightPaneFilesSubTab('git', { openPane: true });
        }
      },
      'inspector.swarm': () => {
        const state = useAppStore.getState();
        if (state.rightPaneOpen && state.rightPaneTab === 'swarm') {
          state.setRightPaneOpen(false);
        } else {
          state.setRightPaneTab('swarm');
        }
      },
      'settings.open': () => {
        useAppStore.getState().setActiveModal('settings');
      },
      'modal.close': () => {
        const state = useAppStore.getState();
        if (state.previewAttachment !== null) {
          state.setPreviewAttachment(null);
          return;
        }
        if (state.activeModal !== null) {
          state.setActiveModal(null);
        }
      },
    }),
    [focusComposer, focusSidebarFilter, paletteInitialMode, switchVisibleSession]
  );

  useKeybindings(shortcutHandlers, getKeybindingContext);

  // T3 Code 200ms Hold-Alt quick-jump badges (1..9) + physical Alt+Digit1..9 selection
  useEffect(() => {
    const clearAltHold = () => {
      if (altHoldTimerRef.current !== null) {
        clearTimeout(altHoldTimerRef.current);
        altHoldTimerRef.current = null;
      }
      setAltHoldVisible(false);
    };

    const resolveJumpTargetId = (index1Based: number): string | null => {
      const state = useAppStore.getState();
      if (!state.sidebarCollapsed && visibleJumpIdsRef.current.length > 0) {
        return visibleJumpIdsRef.current[index1Based - 1] ?? null;
      }
      const serverId = state.activeServerId;
      const all = state.sessionsByServer[serverId] ?? [];
      const childIds = collectChildSessionIds(
        serverId,
        all,
        state.activityBySession,
        state.childSessionRegistry
      );
      const visible = all.filter((s) => !childIds.has(s.session_id) && !s.archived);
      return visible[index1Based - 1]?.session_id ?? null;
    };

    const onKeyDown = (event: KeyboardEvent) => {
      if (event.defaultPrevented || isImeComposing(event)) {
        clearAltHold();
        return;
      }
      const ctx = getKeybindingContext(event);

      // Bare Alt hold -> reveal 1..9 badges after 200ms (suppressed in modals / .xterm)
      if (
        event.key === 'Alt' &&
        !event.ctrlKey &&
        !event.metaKey &&
        !event.shiftKey
      ) {
        if (!ctx.noModal || ctx.terminalFocus) {
          clearAltHold();
          return;
        }
        if (!event.repeat && altHoldTimerRef.current === null) {
          altHoldTimerRef.current = setTimeout(() => {
            altHoldTimerRef.current = null;
            setAltHoldVisible(true);
          }, THREAD_JUMP_HINT_SHOW_DELAY_MS);
        }
        return;
      }

      // Check Alt+Digit1..9 quick-jump
      const jumpIndex = matchAltDigitJump(event, ctx);
      if (jumpIndex !== null) {
        clearAltHold();
        const targetId = resolveJumpTargetId(jumpIndex);
        if (targetId) {
          event.preventDefault();
          event.stopPropagation();
          const state = useAppStore.getState();
          if (targetId !== state.activeSessionId) {
            void state.selectSession(state.activeServerId, targetId);
          }
        }
        return;
      }

      // Any other non-Alt key immediately hides hold badges
      clearAltHold();
    };

    const onKeyUp = (event: KeyboardEvent) => {
      if (event.key === 'Alt' || !event.altKey) {
        clearAltHold();
      }
    };

    const onVisibilityChange = () => {
      if (document.hidden) clearAltHold();
    };

    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('keyup', onKeyUp);
    window.addEventListener('blur', clearAltHold);
    document.addEventListener('visibilitychange', onVisibilityChange);
    return () => {
      clearAltHold();
      window.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('keyup', onKeyUp);
      window.removeEventListener('blur', clearAltHold);
      document.removeEventListener('visibilitychange', onVisibilityChange);
    };
  }, [getKeybindingContext]);

  return (
    <div className="flex h-screen w-screen flex-col overflow-hidden bg-[var(--bg-shell)] text-[var(--ink-primary)]">
      <Titlebar />

      <div className={`flex min-h-0 flex-1 overflow-hidden pr-2 pb-2 ${sidebarCollapsed ? 'pl-2' : ''}`}>
        <Sidebar
          showAltJumpBadges={altHoldVisible}
          onVisibleJumpIdsChange={handleVisibleJumpIdsChange}
        />
        {!sidebarCollapsed && (
          <ResizeHandle
            direction="horizontal"
            onDelta={(d) => setSidebarWidth(useAppStore.getState().sidebarWidth + d)}
          />
        )}

        {/* Codex-style Floating Rounded Main Workspace Sheet */}
        <div
          data-testid="workspace-sheet"
          className="flex min-h-0 min-w-0 flex-1 flex-col overflow-hidden rounded-2xl bg-[var(--bg-canvas)] shadow-[var(--shadow-shell-sheet)]"
        >
          <ChatCanvas />
          {terminalOpen && (
            <ResizeHandle
              direction="vertical"
              onDelta={(d) => setTerminalHeight(useAppStore.getState().terminalHeight - d)}
            />
          )}
          {terminalMounted && (
            <Suspense fallback={null}>
              <TerminalDrawer />
            </Suspense>
          )}
        </div>

        {rightPaneOpen && (
          <>
            <ResizeHandle
              direction="horizontal"
              onDelta={(d) => setRightPaneWidth(useAppStore.getState().rightPaneWidth - d)}
            />
            <Suspense fallback={null}>
              <RightPane />
            </Suspense>
          </>
        )}
      </div>

      {/* Modals */}
      <Suspense fallback={null}>
        {activeModal === 'ecosystem' && <EcosystemModal />}
        {activeModal === 'quota' && <QuotaModal />}
        {activeModal === 'settings' && <SettingsModal />}
        {activeModal === 'add-server' && <AddRemoteServerModal />}
        {activeModal === 'pairing-qr' && <PairingQrModal />}
        {activeModal === 'new-session' && <NewSessionModal />}
        {previewAttachment && <AttachmentPreviewModal />}
        {activeModal === 'command-palette' && (
          <CommandPalette
            initialMode={paletteInitialMode}
            onOpenShortcuts={openShortcuts}
            onFocusComposer={focusComposer}
            onFocusSidebarFilter={focusSidebarFilter}
          />
        )}
        {activeModal === 'shortcuts' && (
          <ShortcutCheatsheetModal onClose={() => useAppStore.getState().setActiveModal(null)} />
        )}
      </Suspense>
      <ToastHost />
    </div>
  );
}

export default App;
