import { useEffect } from 'react';
import { ChatCanvas } from './components/ChatCanvas';
import { AttachmentPreviewModal } from './components/modals/AttachmentPreviewModal';
import { CommandPalette } from './components/modals/CommandPalette';
import { EcosystemModal } from './components/modals/EcosystemModal';
import { QuotaModal } from './components/modals/QuotaModal';
import {
  AddRemoteServerModal,
  NewSessionModal,
  PairingQrModal,
} from './components/modals/ServerModals';
import { SettingsModal } from './components/modals/SettingsModal';
import { ResizeHandle } from './components/ResizeHandle';
import { RightPane } from './components/RightPane';
import { Sidebar } from './components/Sidebar';
import { TerminalDrawer } from './components/TerminalDrawer';
import { Titlebar } from './components/Titlebar';
import { ToastHost } from './components/ToastHost';
import { useAppStore } from './state/useAppStore';

export function App() {
  const initialize = useAppStore((s) => s.initialize);
  const activeModal = useAppStore((s) => s.activeModal);
  const sidebarCollapsed = useAppStore((s) => s.sidebarCollapsed);
  const rightPaneOpen = useAppStore((s) => s.rightPaneOpen);
  const terminalOpen = useAppStore((s) => s.terminalOpen);
  const setSidebarWidth = useAppStore((s) => s.setSidebarWidth);
  const setRightPaneWidth = useAppStore((s) => s.setRightPaneWidth);
  const setTerminalHeight = useAppStore((s) => s.setTerminalHeight);

  useEffect(() => {
    void initialize();
  }, [initialize]);

  // Global keyboard shortcuts (Ctrl+K, Ctrl+N, Ctrl+`, Esc)
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const mod = e.ctrlKey || e.metaKey;
      if (mod && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        const cur = useAppStore.getState().activeModal;
        useAppStore.getState().setActiveModal(cur === 'command-palette' ? null : 'command-palette');
        return;
      }
      if (mod && e.key.toLowerCase() === 'n') {
        e.preventDefault();
        useAppStore.getState().startNewDraft();
        return;
      }
      if (mod && e.key === '`') {
        e.preventDefault();
        const open = useAppStore.getState().terminalOpen;
        useAppStore.getState().setTerminalOpen(!open);
        return;
      }
      if (e.key === 'Escape' && useAppStore.getState().activeModal !== null) {
        useAppStore.getState().setActiveModal(null);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, []);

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
            <>
              <ResizeHandle
                direction="vertical"
                onDelta={(d) => setTerminalHeight(useAppStore.getState().terminalHeight - d)}
              />
              <TerminalDrawer />
            </>
          )}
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
      {activeModal === 'command-palette' && <CommandPalette />}
      <AttachmentPreviewModal />
      <ToastHost />
    </div>
  );
}

export default App;
