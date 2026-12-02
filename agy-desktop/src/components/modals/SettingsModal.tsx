import { useEffect, useState } from 'react';
import {
  Globe,
  KeyRound,
  Keyboard,
  Laptop,
  Moon,
  QrCode,
  RefreshCw,
  RotateCw,
  ShieldCheck,
  Sun,
  Trash2,
} from 'lucide-react';
import { useAppStore } from '../../state/useAppStore';
import type { ProxyMode, ThemeMode } from '../../types/models';
import { ModalShell, ToggleSwitch } from './EcosystemModal';

export function SettingsModal() {
  const preferences = useAppStore((s) => s.preferences);
  const windowsProxy = useAppStore((s) => s.windowsProxy);
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const globalAutoApprove = useAppStore((s) => Boolean(s.globalAutoApproveByServer[s.activeServerId]));

  const setActiveModal = useAppStore((s) => s.setActiveModal);
  const setTheme = useAppStore((s) => s.setTheme);
  const updatePreferences = useAppStore((s) => s.updatePreferences);
  const updateProxyConfig = useAppStore((s) => s.updateProxyConfig);
  const reloadProxy = useAppStore((s) => s.reloadProxy);
  const setGlobalAutoApproveAll = useAppStore((s) => s.setGlobalAutoApproveAll);
  const restartLocalBridge = useAppStore((s) => s.restartLocalBridge);
  const removeRemoteServer = useAppStore((s) => s.removeRemoteServer);
  const launchAgyLoginFlow = useAppStore((s) => s.launchAgyLoginFlow);

  const activeServer = servers.find((s) => s.id === activeServerId) ?? servers[0];
  const localServer = servers.find((s) => s.isLocal);
  const remoteServers = servers.filter((s) => !s.isLocal);
  const proxy = activeServer?.proxyStatus;

  const [proxyMode, setProxyMode] = useState<ProxyMode>(proxy?.mode ?? 'system');
  const [manualUrl, setManualUrl] = useState(proxy?.manual_url ?? proxy?.https_proxy ?? 'http://127.0.0.1:7897');
  const [manualNoProxy, setManualNoProxy] = useState(
    proxy?.manual_no_proxy ?? proxy?.no_proxy ?? 'localhost,127.0.0.1,::1'
  );
  const [savingProxy, setSavingProxy] = useState(false);

  useEffect(() => {
    if (proxy) {
      setProxyMode(proxy.mode);
      if (proxy.manual_url) setManualUrl(proxy.manual_url);
      if (proxy.manual_no_proxy) setManualNoProxy(proxy.manual_no_proxy);
    }
  }, [proxy]);

  const handleSaveProxy = async () => {
    setSavingProxy(true);
    try {
      await updateProxyConfig({
        mode: proxyMode,
        manual_url: proxyMode === 'manual' ? manualUrl.trim() : undefined,
        manual_no_proxy: proxyMode === 'manual' ? manualNoProxy.trim() : undefined,
        apply_now: true,
      });
    } finally {
      setSavingProxy(false);
    }
  };

  return (
    <ModalShell
      title="Settings"
      subtitle="System proxy synchronization, appearance, local bridge & remote nodes"
      onClose={() => setActiveModal(null)}
      maxWidth="max-w-2xl"
    >
      <div className="space-y-6">
        {/* 1. System Proxy Auto-Injection */}
        <section className="space-y-3">
          <div className="flex items-center justify-between">
            <div className="flex items-center gap-2 text-[13px] font-semibold text-[var(--ink-primary)]">
              <Globe className="h-4 w-4 text-[var(--accent)]" />
              <span>System Proxy Sync (No TUN Mode Required)</span>
            </div>
            <button
              type="button"
              onClick={() => void reloadProxy(true)}
              className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]"
            >
              <RefreshCw className="h-3 w-3" />
              Reload Proxy Now
            </button>
          </div>

          <div className="grid grid-cols-3 gap-2">
            {(
              [
                { id: 'system', title: 'Windows System Proxy', desc: 'Auto-follow WinINET & PAC' },
                { id: 'manual', title: 'Manual Proxy', desc: 'Custom HTTP/SOCKS URL' },
                { id: 'direct', title: 'Direct', desc: 'Bypass all proxy env vars' },
              ] as const
            ).map((opt) => (
              <button
                key={opt.id}
                type="button"
                onClick={() => setProxyMode(opt.id)}
                className={`rounded-xl border p-3 text-left transition ${
                  proxyMode === opt.id
                    ? 'border-[var(--accent)] bg-[var(--accent-soft)]'
                    : 'border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] hover:border-[var(--border-strong)]'
                }`}
              >
                <div className="text-[12.5px] font-semibold text-[var(--ink-primary)]">
                  {opt.title}
                </div>
                <div className="mt-0.5 text-[11px] text-[var(--ink-muted)]">{opt.desc}</div>
              </button>
            ))}
          </div>

          {proxyMode === 'manual' && (
            <div className="grid grid-cols-2 gap-2.5">
              <label className="block text-[11.5px] text-[var(--ink-muted)]">
                Proxy URL
                <input
                  value={manualUrl}
                  onChange={(e) => setManualUrl(e.target.value)}
                  placeholder="http://127.0.0.1:7897"
                  className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1.5 font-mono text-[12px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
                />
              </label>
              <label className="block text-[11.5px] text-[var(--ink-muted)]">
                NO_PROXY bypass list
                <input
                  value={manualNoProxy}
                  onChange={(e) => setManualNoProxy(e.target.value)}
                  placeholder="localhost,127.0.0.1,::1"
                  className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1.5 font-mono text-[12px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
                />
              </label>
            </div>
          )}

          {windowsProxy && (
            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3 text-[11.5px] text-[var(--ink-secondary)]">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span>
                  Detected WinINET ({windowsProxy.source || 'registry'}):{' '}
                  <code className="rounded bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[11px]">
                    {windowsProxy.enabled
                      ? windowsProxy.resolved_https || windowsProxy.server || 'PAC'
                      : 'Disabled (Direct)'}
                  </code>
                </span>
                {windowsProxy.auto_config_url && (
                  <span className="font-mono text-[11px] text-[var(--ink-faint)]">
                    PAC: {windowsProxy.auto_config_url}
                  </span>
                )}
              </div>
              {windowsProxy.resolved_no_proxy && (
                <div className="mt-1 truncate font-mono text-[10.5px] text-[var(--ink-faint)]">
                  NO_PROXY: {windowsProxy.resolved_no_proxy}
                </div>
              )}
            </div>
          )}

          <div className="flex justify-end">
            <button
              type="button"
              disabled={savingProxy}
              onClick={() => void handleSaveProxy()}
              className="rounded-lg bg-[var(--ink-primary)] px-3.5 py-1.5 text-[12px] font-medium text-[var(--bg-surface)] hover:opacity-90 disabled:opacity-50"
            >
              {savingProxy ? 'Applying…' : 'Apply Proxy Settings'}
            </button>
          </div>
        </section>

        {/* 2. Appearance */}
        <section className="space-y-2.5 border-t border-[var(--border-subtle)] pt-5">
          <div className="text-[13px] font-semibold text-[var(--ink-primary)]">Appearance</div>
          <div className="grid grid-cols-3 gap-2">
            {(
              [
                { id: 'system', label: 'System', icon: Laptop },
                { id: 'light', label: 'Soft Light', icon: Sun },
                { id: 'dark', label: 'Warm Dark', icon: Moon },
              ] as { id: ThemeMode; label: string; icon: typeof Sun }[]
            ).map((opt) => {
              const Icon = opt.icon;
              return (
                <button
                  key={opt.id}
                  type="button"
                  onClick={() => void setTheme(opt.id)}
                  className={`flex items-center justify-center gap-2 rounded-xl border py-2.5 text-[12.5px] font-medium transition ${
                    preferences.theme === opt.id
                      ? 'border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent-ink)]'
                      : 'border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] text-[var(--ink-secondary)] hover:border-[var(--border-strong)]'
                  }`}
                >
                  <Icon className="h-4 w-4" />
                  <span>{opt.label}</span>
                </button>
              );
            })}
          </div>
        </section>

        {/* 3. Local Bridge & Remote Access */}
        <section className="space-y-3 border-t border-[var(--border-subtle)] pt-5">
          <div className="flex items-center justify-between">
            <div className="text-[13px] font-semibold text-[var(--ink-primary)]">
              Local Bridge & Mobile Pairing
            </div>
            <div className="flex items-center gap-1.5">
              <button
                type="button"
                onClick={() => setActiveModal('pairing-qr')}
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)]"
              >
                <QrCode className="h-3.5 w-3.5" />
                Pairing QR
              </button>
              <button
                type="button"
                onClick={() => void restartLocalBridge()}
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]"
              >
                <RotateCw className="h-3 w-3" />
                Restart Bridge
              </button>
            </div>
          </div>

          {localServer && (
            <div className="grid grid-cols-2 gap-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3 text-[12px]">
              <div>
                <div className="text-[10.5px] uppercase tracking-wider text-[var(--ink-faint)]">
                  Local Loopback Channel
                </div>
                <div className="mt-0.5 font-mono text-[11.5px] text-[var(--ink-primary)]">
                  {localServer.baseUrl}
                </div>
              </div>
              <div>
                <div className="text-[10.5px] uppercase tracking-wider text-[var(--ink-faint)]">
                  Private LAN / Tailscale Direct URLs
                </div>
                <div className="mt-0.5 space-y-0.5 font-mono text-[11.5px] text-[var(--ink-primary)]">
                  {(localServer.remoteUrls && localServer.remoteUrls.length > 0
                    ? localServer.remoteUrls
                    : [localServer.remoteUrl]
                  ).map((u) => (
                    <div key={u} className="truncate">
                      {u}
                    </div>
                  ))}
                </div>
              </div>
            </div>
          )}

          {remoteServers.length > 0 && (
            <div className="space-y-1.5">
              <div className="text-[11.5px] font-medium text-[var(--ink-muted)]">
                Saved Remote Machines ({remoteServers.length})
              </div>
              {remoteServers.map((srv) => (
                <div
                  key={srv.id}
                  className="flex items-center justify-between rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-2 text-[12px]"
                >
                  <div className="min-w-0">
                    <div className="flex items-center gap-1.5">
                      <span className="font-medium text-[var(--ink-primary)]">{srv.name}</span>
                      <span className="rounded-full bg-[var(--ok)]/10 px-1.5 py-0.5 text-[10px] font-medium text-[var(--ok)]">
                        Direct · No Proxy
                      </span>
                    </div>
                    <div className="truncate font-mono text-[11px] text-[var(--ink-muted)]">
                      {srv.baseUrl}
                    </div>
                  </div>
                  <button
                    type="button"
                    onClick={() => void removeRemoteServer(srv.id)}
                    className="rounded-lg p-1.5 text-[var(--ink-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                  >
                    <Trash2 className="h-3.5 w-3.5" />
                  </button>
                </div>
              ))}
            </div>
          )}
        </section>

        {/* 4. Desktop Behavior */}
        <section className="space-y-2.5 border-t border-[var(--border-subtle)] pt-5">
          <div className="text-[13px] font-semibold text-[var(--ink-primary)]">Desktop Behavior</div>
          <div className="space-y-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3">
            <div className="flex items-center justify-between">
              <div>
                <div className="text-[12.5px] font-medium text-[var(--ink-primary)]">
                  Close to System Tray
                </div>
                <div className="text-[11px] text-[var(--ink-muted)]">
                  Keep local bridge and active remote notifications alive when closing the window
                </div>
              </div>
              <ToggleSwitch
                checked={preferences.close_to_tray}
                label="Close to tray"
                onChange={(v) => void updatePreferences({ close_to_tray: v })}
              />
            </div>
            <div className="flex items-center justify-between border-t border-[var(--border-subtle)] pt-2">
              <div>
                <div className="text-[12.5px] font-medium text-[var(--ink-primary)]">
                  Launch at Windows Login
                </div>
                <div className="text-[11px] text-[var(--ink-muted)]">
                  Start Antigravity quietly when signing into Windows
                </div>
              </div>
              <ToggleSwitch
                checked={preferences.launch_at_login}
                label="Launch at login"
                onChange={(v) => void updatePreferences({ launch_at_login: v })}
              />
            </div>
            <div className="flex items-center justify-between border-t border-[var(--border-subtle)] pt-2">
              <div className="pr-3">
                <div className="flex items-center gap-1.5 text-[12.5px] font-medium text-[var(--ink-primary)]">
                  <span>Auto-Approve All Permissions</span>
                  {globalAutoApprove && (
                    <span className="rounded-full bg-[var(--warn-soft)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--warn)]">
                      Bypass Active
                    </span>
                  )}
                </div>
                <div className="text-[11px] text-[var(--ink-muted)]">
                  Automatically approve all file edits and terminal commands across sessions on this bridge without interrupting prompts
                </div>
              </div>
              <ToggleSwitch
                checked={globalAutoApprove}
                label="Auto-Approve All Permissions"
                onChange={(v) => void setGlobalAutoApproveAll(v)}
              />
            </div>
          </div>
        </section>

        {/* 5. Keyboard Shortcuts & ToS Compliance */}
        <section className="grid grid-cols-1 gap-3 border-t border-[var(--border-subtle)] pt-5 md:grid-cols-2">
          <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
            <div className="mb-2 flex items-center gap-1.5 text-[12px] font-semibold text-[var(--ink-primary)]">
              <Keyboard className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
              Keyboard Shortcuts
            </div>
            <ul className="m-0 space-y-1 p-0 list-none text-[11.5px] text-[var(--ink-secondary)]">
              <li className="flex justify-between">
                <span>Command Palette</span>
                <kbd className="rounded bg-[var(--bg-surface)] px-1.5 font-mono text-[10.5px]">Ctrl+K</kbd>
              </li>
              <li className="flex justify-between">
                <span>New Thread</span>
                <kbd className="rounded bg-[var(--bg-surface)] px-1.5 font-mono text-[10.5px]">Ctrl+N</kbd>
              </li>
              <li className="flex justify-between">
                <span>Toggle Terminal</span>
                <kbd className="rounded bg-[var(--bg-surface)] px-1.5 font-mono text-[10.5px]">Ctrl+`</kbd>
              </li>
              <li className="flex justify-between">
                <span>Stop Generation</span>
                <kbd className="rounded bg-[var(--bg-surface)] px-1.5 font-mono text-[10.5px]">Esc</kbd>
              </li>
            </ul>
          </div>

          <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
            <div className="mb-1.5 flex items-center gap-1.5 text-[12px] font-semibold text-[var(--ink-primary)]">
              <ShieldCheck className="h-3.5 w-3.5 text-[var(--ok)]" />
              Official agy ToS Compliance
            </div>
            <p className="m-0 text-[11.5px] leading-relaxed text-[var(--ink-muted)]">
              Strictly drives the unmodified official <code className="font-mono">agy</code> CLI
              over ACP. Never reads or exposes <code className="font-mono">~/.gemini</code>.
            </p>
            <button
              type="button"
              onClick={() => void launchAgyLoginFlow()}
              className="mt-2.5 inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)]"
            >
              <KeyRound className="h-3.5 w-3.5" />
              Launch agy acp --login
            </button>
          </div>
        </section>
      </div>
    </ModalShell>
  );
}
