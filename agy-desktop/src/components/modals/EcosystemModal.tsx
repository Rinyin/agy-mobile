import { useState, type ReactNode } from 'react';
import { Bot, Package, Plus, Plug, RefreshCw, Trash2, X } from 'lucide-react';
import { useImeComposition } from '../../lib/ime';
import { useAppStore } from '../../state/useAppStore';

export function ModalShell({
  title,
  subtitle,
  onClose,
  maxWidth = 'max-w-2xl',
  headerExtra,
  children,
}: {
  title: string;
  subtitle?: string;
  onClose: () => void;
  maxWidth?: string;
  headerExtra?: ReactNode;
  children: ReactNode;
}) {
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
        aria-label={title}
        className={`flex max-h-[84vh] w-full ${maxWidth} flex-col overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-[var(--shadow-popover)]`}
      >
        <div className="flex shrink-0 items-center justify-between gap-3 border-b border-[var(--border-subtle)] px-5 py-3.5">
          <div>
            <h2 className="m-0 text-[15px] font-semibold text-[var(--ink-primary)]">{title}</h2>
            {subtitle && <p className="mt-0.5 mb-0 text-[12px] text-[var(--ink-muted)]">{subtitle}</p>}
          </div>
          <div className="flex items-center gap-2">
            {headerExtra}
            <button
              type="button"
              onClick={onClose}
              aria-label="Close dialog"
              className="flex h-7 w-7 items-center justify-center rounded-lg text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <X className="h-4 w-4" />
            </button>
          </div>
        </div>
        <div className="min-h-0 flex-1 overflow-y-auto p-5">{children}</div>
      </div>
    </div>
  );
}

export function EcosystemModal() {
  const setActiveModal = useAppStore((s) => s.setActiveModal);
  const mcpServers = useAppStore((s) => s.mcpServers);
  const mcpAvailable = useAppStore((s) => s.mcpAvailable);
  const mcpReason = useAppStore((s) => s.mcpReason);
  const plugins = useAppStore((s) => s.plugins);
  const pluginsAvailable = useAppStore((s) => s.pluginsAvailable);
  const pluginsReason = useAppStore((s) => s.pluginsReason);
  const agents = useAppStore((s) => s.agents);
  const agentsAvailable = useAppStore((s) => s.agentsAvailable);
  const agentsReason = useAppStore((s) => s.agentsReason);
  const loading = useAppStore((s) => s.ecosystemLoading);

  const refreshEcosystem = useAppStore((s) => s.refreshEcosystem);
  const addMcpServer = useAppStore((s) => s.addMcpServer);
  const toggleMcpServer = useAppStore((s) => s.toggleMcpServer);
  const removeMcpServer = useAppStore((s) => s.removeMcpServer);
  const installPlugin = useAppStore((s) => s.installPlugin);
  const togglePlugin = useAppStore((s) => s.togglePlugin);
  const uninstallPlugin = useAppStore((s) => s.uninstallPlugin);

  const [tab, setTab] = useState<'mcp' | 'plugins' | 'agents'>('mcp');
  const [showAddMcp, setShowAddMcp] = useState(false);
  const [mcpName, setMcpName] = useState('');
  const [mcpTransport, setMcpTransport] = useState<'stdio' | 'http' | 'sse'>('stdio');
  const [mcpCommand, setMcpCommand] = useState('');
  const [mcpArgs, setMcpArgs] = useState('');
  const [mcpUrl, setMcpUrl] = useState('');
  const [pluginTarget, setPluginTarget] = useState('');
  const ime = useImeComposition();

  const handleAddMcp = async () => {
    if (!mcpName.trim()) return;
    await addMcpServer({
      name: mcpName.trim(),
      transport: mcpTransport,
      command: mcpTransport === 'stdio' ? mcpCommand.trim() : undefined,
      args:
        mcpTransport === 'stdio' && mcpArgs.trim()
          ? mcpArgs.trim().split(/\s+/)
          : undefined,
      url: mcpTransport !== 'stdio' ? mcpUrl.trim() : undefined,
    });
    setMcpName('');
    setMcpCommand('');
    setMcpArgs('');
    setMcpUrl('');
    setShowAddMcp(false);
  };

  const handleInstallPlugin = async () => {
    if (!pluginTarget.trim()) return;
    await installPlugin(pluginTarget.trim());
    setPluginTarget('');
  };

  return (
    <ModalShell
      title="MCP & Extensions"
      subtitle="Managed exclusively through official agy mcp, agy plugin, and agy agents commands"
      onClose={() => setActiveModal(null)}
      headerExtra={
        <button
          type="button"
          onClick={() => void refreshEcosystem()}
          className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]"
        >
          <RefreshCw className={`h-3 w-3 ${loading ? 'animate-spin' : ''}`} />
          Refresh
        </button>
      }
    >
      <div className="mb-4 flex items-center gap-1 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-1">
        {(
          [
            { id: 'mcp', label: `MCP Servers (${mcpServers.length})`, icon: Plug },
            { id: 'plugins', label: `Plugins (${plugins.length})`, icon: Package },
            { id: 'agents', label: `Agents (${agents.length})`, icon: Bot },
          ] as const
        ).map((t) => {
          const Icon = t.icon;
          return (
            <button
              key={t.id}
              type="button"
              onClick={() => setTab(t.id)}
              className={`flex flex-1 items-center justify-center gap-1.5 rounded-lg py-1.5 text-[12px] font-medium transition ${
                tab === t.id
                  ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                  : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
              }`}
            >
              <Icon className="h-3.5 w-3.5" />
              <span>{t.label}</span>
            </button>
          );
        })}
      </div>

      {tab === 'mcp' && (
        <div className="space-y-3">
          {!mcpAvailable ? (
            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-4 text-[12.5px] text-[var(--ink-muted)]">
              MCP management unavailable on this bridge: {mcpReason || 'Unsupported endpoint'}
            </div>
          ) : (
            <>
              <div className="flex justify-end">
                <button
                  type="button"
                  onClick={() => setShowAddMcp((v) => !v)}
                  className="inline-flex items-center gap-1.5 rounded-lg bg-[var(--ink-primary)] px-3 py-1.5 text-[12px] font-medium text-[var(--bg-surface)] hover:opacity-90"
                >
                  <Plus className="h-3.5 w-3.5" />
                  Add MCP Server
                </button>
              </div>

              {showAddMcp && (
                <div className="space-y-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
                  <div className="grid grid-cols-2 gap-2.5">
                    <input
                      value={mcpName}
                      onChange={(e) => setMcpName(e.target.value)}
                      {...ime.compositionProps}
                      onKeyDown={(e) => {
                        if (ime.isComposing(e)) return;
                        if (e.key === 'Enter') void handleAddMcp();
                      }}
                      placeholder="Server name (e.g. github)"
                      className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 text-[12.5px] focus:border-[var(--border-focus)] focus:outline-none"
                    />
                    <select
                      value={mcpTransport}
                      onChange={(e) => setMcpTransport(e.target.value as 'stdio' | 'http' | 'sse')}
                      className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 text-[12.5px] focus:outline-none"
                    >
                      <option value="stdio">stdio</option>
                      <option value="http">http</option>
                      <option value="sse">sse</option>
                    </select>
                  </div>
                  {mcpTransport === 'stdio' ? (
                    <div className="grid grid-cols-2 gap-2.5">
                      <input
                        value={mcpCommand}
                        onChange={(e) => setMcpCommand(e.target.value)}
                        {...ime.compositionProps}
                        onKeyDown={(e) => {
                          if (ime.isComposing(e)) return;
                          if (e.key === 'Enter') void handleAddMcp();
                        }}
                        placeholder="Command (e.g. npx)"
                        className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[12px] focus:outline-none"
                      />
                      <input
                        value={mcpArgs}
                        onChange={(e) => setMcpArgs(e.target.value)}
                        {...ime.compositionProps}
                        onKeyDown={(e) => {
                          if (ime.isComposing(e)) return;
                          if (e.key === 'Enter') void handleAddMcp();
                        }}
                        placeholder="Args (space-separated)"
                        className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[12px] focus:outline-none"
                      />
                    </div>
                  ) : (
                    <input
                      value={mcpUrl}
                      onChange={(e) => setMcpUrl(e.target.value)}
                      {...ime.compositionProps}
                      onKeyDown={(e) => {
                        if (ime.isComposing(e)) return;
                        if (e.key === 'Enter') void handleAddMcp();
                      }}
                      placeholder="Server URL (e.g. http://127.0.0.1:4120/mcp)"
                      className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[12px] focus:outline-none"
                    />
                  )}
                  <div className="flex justify-end gap-2">
                    <button
                      type="button"
                      onClick={() => setShowAddMcp(false)}
                      className="rounded-lg px-3 py-1 text-[12px] text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)]"
                    >
                      Cancel
                    </button>
                    <button
                      type="button"
                      onClick={() => void handleAddMcp()}
                      className="rounded-lg bg-[var(--accent)] px-3 py-1 text-[12px] font-medium text-white hover:bg-[var(--accent-hover)]"
                    >
                      Save MCP
                    </button>
                  </div>
                </div>
              )}

              <div className="space-y-2">
                {mcpServers.map((srv) => (
                  <div
                    key={srv.name}
                    className="flex items-center justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3.5 py-2.5"
                  >
                    <div className="min-w-0">
                      <div className="flex items-center gap-2">
                        <span className="font-mono text-[12.5px] font-semibold text-[var(--ink-primary)]">
                          {srv.name}
                        </span>
                        <span className="rounded bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10.5px] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)]">
                          {srv.transport}
                        </span>
                      </div>
                      <div className="mt-0.5 truncate font-mono text-[11.5px] text-[var(--ink-muted)]">
                        {srv.command_or_url || srv.raw_line}
                      </div>
                    </div>
                    <div className="flex shrink-0 items-center gap-2">
                      <ToggleSwitch
                        checked={srv.enabled}
                        label={`Toggle ${srv.name}`}
                        onChange={(v) => void toggleMcpServer(srv.name, v)}
                      />
                      <button
                        type="button"
                        onClick={() => void removeMcpServer(srv.name)}
                        title="Remove MCP server"
                        className="rounded-lg p-1.5 text-[var(--ink-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                      >
                        <Trash2 className="h-3.5 w-3.5" />
                      </button>
                    </div>
                  </div>
                ))}
                {mcpServers.length === 0 && (
                  <div className="py-6 text-center text-[12.5px] text-[var(--ink-faint)]">
                    No MCP servers configured.
                  </div>
                )}
              </div>
            </>
          )}
        </div>
      )}

      {tab === 'plugins' && (
        <div className="space-y-3">
          {!pluginsAvailable ? (
            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-4 text-[12.5px] text-[var(--ink-muted)]">
              Plugins unavailable: {pluginsReason || 'Unsupported on this bridge'}
            </div>
          ) : (
            <>
              <div className="flex gap-2">
                <input
                  value={pluginTarget}
                  onChange={(e) => setPluginTarget(e.target.value)}
                  {...ime.compositionProps}
                  onKeyDown={(e) => {
                    if (ime.isComposing(e)) return;
                    if (e.key === 'Enter') void handleInstallPlugin();
                  }}
                  placeholder="Install plugin by name or marketplace id (e.g. cloudflare)…"
                  className="flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[12.5px] focus:border-[var(--border-focus)] focus:outline-none"
                />
                <button
                  type="button"
                  onClick={() => void handleInstallPlugin()}
                  className="rounded-lg bg-[var(--ink-primary)] px-3.5 py-1.5 text-[12px] font-medium text-[var(--bg-surface)] hover:opacity-90"
                >
                  Install
                </button>
              </div>
              <div className="space-y-2">
                {plugins.map((pl) => (
                  <div
                    key={pl.name}
                    className="flex items-start justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3.5 py-2.5"
                  >
                    <div className="min-w-0">
                      <div className="flex items-center gap-2">
                        <span className="text-[13px] font-semibold text-[var(--ink-primary)]">
                          {pl.name}
                        </span>
                        {pl.version && (
                          <span className="font-mono text-[11px] text-[var(--ink-faint)]">
                            v{pl.version}
                          </span>
                        )}
                        {pl.marketplace && (
                          <span className="rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)]">
                            {pl.marketplace}
                          </span>
                        )}
                      </div>
                      {pl.description && (
                        <p className="mt-1 mb-0 text-[12px] text-[var(--ink-muted)]">
                          {pl.description}
                        </p>
                      )}
                    </div>
                    <div className="flex shrink-0 items-center gap-2">
                      <ToggleSwitch
                        checked={pl.enabled}
                        label={`Toggle ${pl.name}`}
                        onChange={(v) => void togglePlugin(pl.name, v)}
                      />
                      <button
                        type="button"
                        onClick={() => void uninstallPlugin(pl.name)}
                        title="Uninstall plugin"
                        className="rounded-lg p-1.5 text-[var(--ink-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                      >
                        <Trash2 className="h-3.5 w-3.5" />
                      </button>
                    </div>
                  </div>
                ))}
              </div>
            </>
          )}
        </div>
      )}

      {tab === 'agents' && (
        <div className="space-y-2">
          {!agentsAvailable ? (
            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-4 text-[12.5px] text-[var(--ink-muted)]">
              Agents unavailable: {agentsReason || 'Unsupported on this bridge'}
            </div>
          ) : (
            agents.map((ag) => (
              <div
                key={ag.name}
                className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3.5 py-2.5"
              >
                <div className="flex items-center justify-between">
                  <span className="font-mono text-[12.5px] font-semibold text-[var(--ink-primary)]">
                    {ag.name}
                  </span>
                  {ag.source && (
                    <span className="rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10.5px] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)]">
                      {ag.source}
                    </span>
                  )}
                </div>
                {ag.description && (
                  <p className="mt-1 mb-0 text-[12px] text-[var(--ink-muted)]">{ag.description}</p>
                )}
              </div>
            ))
          )}
        </div>
      )}
    </ModalShell>
  );
}

export function ToggleSwitch({
  checked,
  onChange,
  label,
}: {
  checked: boolean;
  onChange: (next: boolean) => void;
  label: string;
}) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      aria-label={label}
      onClick={() => onChange(!checked)}
      className={`relative inline-flex h-5 w-9 shrink-0 items-center rounded-full transition-colors ${
        checked ? 'bg-[var(--accent)]' : 'bg-[var(--border-strong)]'
      }`}
    >
      <span
        className={`inline-block h-3.5 w-3.5 transform rounded-full bg-white shadow transition-transform ${
          checked ? 'translate-x-[18px]' : 'translate-x-[3px]'
        }`}
      />
    </button>
  );
}
