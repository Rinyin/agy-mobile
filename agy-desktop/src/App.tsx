import { useCallback, useEffect, useMemo, useState } from 'react';
import { ChatCanvas } from './components/ChatCanvas';
import { AttachmentPreviewModal } from './components/modals/AttachmentPreviewModal';
import { CommandPalette, type PaletteMode } from './components/modals/CommandPalette';
import { EcosystemModal } from './components/modals/EcosystemModal';
import { QuotaModal } from './components/modals/QuotaModal';
import {
  AddRemoteServerModal,
  NewSessionModal,
  PairingQrModal,
} from './components/modals/ServerModals';
import { SettingsModal } from './components/modals/SettingsModal';
import { ShortcutCheatsheetModal } from './components/modals/ShortcutCheatsheetModal';
import { ResizeHandle } from './components/ResizeHandle';
import { RightPane } from './components/RightPane';
import { Sidebar } from './components/Sidebar';
import { TerminalDrawer } from './components/TerminalDrawer';
import { Titlebar } from './components/Titlebar';
import { ToastHost } from './components/ToastHost';
import {
  isEditableTarget,
  isTerminalTarget,
  useKeybindings,
  type KeybindingContext,
  type ShortcutHandlers,
} from './lib/keybindings';
import { collectChildSessionIds } from './state/childSessions';
import { PROJECT_FILTER_ALL, PROJECT_FILTER_NONE, useAppStore } from './state/useAppStore';

export function App() {
  const initialize = useAppStore((s) => s.initialize);
  const activeModal = useAppStore((s) => s.activeModal);
  const sidebarCollapsed = useAppStore((s) => s.sidebarCollapsed);
  const rightPaneOpen = useAppStore((s) => s.rightPaneOpen);
  const terminalOpen = useAppStore((s) => s.terminalOpen);
  const setSidebarWidth = useAppStore((s) => s.setSidebarWidth);
  const setRightPaneWidth = useAppStore((s) => s.setRightPaneWidth);
  const setTerminalHeight = useAppStore((s) => s.setTerminalHeight);

  // Local UI modal state kept standalone so fe-palette compiles cleanly before store merge
  const [shortcutsOpen, setShortcutsOpen] = useState(false);
  const [paletteInitialMode, setPaletteInitialMode] = useState<PaletteMode>('all');
  // Lazy-mount TerminalDrawer on first open, then keep alive via CSS hidden so ConPTY shells persist
  const [terminalMounted, setTerminalMounted] = useState(terminalOpen);

  useEffect(() => {
    void initialize();
  }, [initialize]);

  useEffect(() => {
    if (terminalOpen) {
      setTerminalMounted(true);
    }
  }, [terminalOpen]);

  useEffect(() => {
    if (activeModal !== null && shortcutsOpen) {
      setShortcutsOpen(false);
    }
  }, [activeModal, shortcutsOpen]);

  const focusComposer = useCallback(() => {
    const el = document.querySelector<HTMLTextAreaElement>('textarea[aria-label="Prompt input"]');
    el?.focus();
  }, []);

  const focusSidebarFilter = useCallback(() => {
    const state = useAppStore.getState();
    if (state.sidebarCollapsed) {
      state.setSidebarCollapsed(false);
    }
    requestAnimationFrame(() => {
      const input = document.querySelector<HTMLInputElement>(
        'input[aria-label="Search threads input"]'
      );
      if (input) {
        input.focus();
        input.select();
        return;
      }
      const trigger = document.querySelector<HTMLButtonElement>('button[aria-label="Search threads"]');
      if (trigger) {
        trigger.click();
        requestAnimationFrame(() => {
          document
            .querySelector<HTMLInputElement>('input[aria-label="Search threads input"]')
            ?.focus();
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

    const visible = all.filter((sess) => !childIds.has(sess.session_id));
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
    useAppStore.getState().setActiveModal(null);
    setShortcutsOpen(true);
  }, []);

  const getKeybindingContext = useCallback(
    (event: KeyboardEvent): KeybindingContext => {
      const state = useAppStore.getState();
      const modalOpen = state.activeModal !== null || shortcutsOpen || state.previewAttachment !== null;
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
    },
    [shortcutsOpen]
  );

  const shortcutHandlers = useMemo<ShortcutHandlers>(
    () => ({
      'palette.open': () => {
        const state = useAppStore.getState();
        setShortcutsOpen(false);
        if (state.activeModal === 'command-palette' && paletteInitialMode === 'all') {
          state.setActiveModal(null);
        } else {
          setPaletteInitialMode('all');
          state.setActiveModal('command-palette');
        }
      },
      'palette.quickOpen': () => {
        const state = useAppStore.getState();
        setShortcutsOpen(false);
        if (state.activeModal === 'command-palette' && paletteInitialMode === 'files') {
          state.setActiveModal(null);
        } else {
          setPaletteInitialMode('files');
          state.setActiveModal('command-palette');
        }
      },
      'shortcuts.open': () => {
        setShortcutsOpen((prev) => {
          const next = !prev;
          if (next) {
            useAppStore.getState().setActiveModal(null);
          }
          return next;
        });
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
        if (state.rightPaneOpen && state.rightPaneTab === 'files') {
          state.setRightPaneOpen(false);
        } else {
          state.setRightPaneTab('files');
        }
      },
      'inspector.git': () => {
        useAppStore.getState().setRightPaneTab('files');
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
        setShortcutsOpen(false);
        useAppStore.getState().setActiveModal('settings');
      },
      'modal.close': () => {
        const state = useAppStore.getState();
        if (shortcutsOpen) {
          setShortcutsOpen(false);
          return;
        }
        if (state.previewAttachment !== null) {
          state.setPreviewAttachment(null);
          return;
        }
        if (state.activeModal !== null) {
          state.setActiveModal(null);
        }
      },
    }),
    [focusComposer, focusSidebarFilter, paletteInitialMode, shortcutsOpen, switchVisibleSession]
  );

  useKeybindings(shortcutHandlers, getKeybindingContext);

  return (
    <div className="flex h-screen w-screen flex-col overflow-hidden bg-[var(--bg-shell)] text-[var(--ink-primary)]">
      <Titlebar />

      <div className={`flex min-h-0 flex-1 overflow-hidden pr-2 pb-2 ${sidebarCollapsed ? 'pl-2' : ''}`}>
        <Sidebar />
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
          {terminalMounted && <TerminalDrawer />}
        </div>

        {rightPaneOpen && (
          <>
            <ResizeHandle
              direction="horizontal"
              onDelta={(d) => setRightPaneWidth(useAppStore.getState().rightPaneWidth - d)}
            />
            <RightPane />
          </>
        )}
      </div>

      {/* Modals */}
      {activeModal === 'ecosystem' && <EcosystemModal />}
      {activeModal === 'quota' && <QuotaModal />}
      {activeModal === 'settings' && <SettingsModal />}
      {activeModal === 'add-server' && <AddRemoteServerModal />}
      {activeModal === 'pairing-qr' && <PairingQrModal />}
      {activeModal === 'new-session' && <NewSessionModal />}
      {activeModal === 'command-palette' && (
        <CommandPalette
          initialMode={paletteInitialMode}
          onOpenShortcuts={openShortcuts}
          onFocusComposer={focusComposer}
          onFocusSidebarFilter={focusSidebarFilter}
        />
      )}
      {shortcutsOpen && <ShortcutCheatsheetModal onClose={() => setShortcutsOpen(false)} />}
      <AttachmentPreviewModal />
      <ToastHost />
    </div>
  );
}

export default App;
