import { useRef, useState, type ReactNode } from 'react';
import { Bot, Package, Plus, Plug, RefreshCw, Trash2, X } from 'lucide-react';
import { useImeComposition } from '../../lib/ime';
import { useFocusTrap } from '../../lib/useFocusTrap';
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
  const dialogRef = useRef<HTMLDivElement>(null);
  useFocusTrap(dialogRef, true);

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-[var(--bg-overlay)] p-4 backdrop-blur-[2px]"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div
        ref={dialogRef}
        tabIndex={-1}
        role="dialog"
        aria-modal="true"
        aria-label={title}
        className={`flex max-h-[84vh] w-full ${maxWidth} flex-col overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-[var(--shadow-popover)] focus:outline-none`}
      >
        <div className="flex shrink-0 items-center justify-between gap-3 border-b border-[var(--border-subtle)] px-5 py-3.5">
          <div className="min-w-0 flex-1">
            <h2 className="m-0 truncate text-[15px] font-semibold text-[var(--ink-primary)]">
              {title}
            </h2>
            {subtitle && (
              <p className="mt-0.5 mb-0 text-[12px] leading-snug text-[var(--ink-muted)]">
                {subtitle}
              </p>
            )}
          </div>
          <div className="flex shrink-0 items-center gap-2">
            {headerExtra}
            <button
              type="button"
              onClick={onClose}
              aria-label="关闭弹窗"
              title="关闭"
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
  const pushToast = useAppStore((s) => s.pushToast);

  const [tab, setTab] = useState<'mcp' | 'plugins' | 'agents'>('mcp');
  const [showAddMcp, setShowAddMcp] = useState(false);
  const [mcpName, setMcpName] = useState('');
  const [mcpTransport, setMcpTransport] = useState<'stdio' | 'http' | 'sse'>('stdio');
  const [mcpCommand, setMcpCommand] = useState('');
  const [mcpArgs, setMcpArgs] = useState('');
  const [mcpUrl, setMcpUrl] = useState('');
  const [pluginTarget, setPluginTarget] = useState('');
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const ime = useImeComposition();

  const runAction = async (key: string, fn: () => Promise<void>, errorTitle: string) => {
    setBusyKey(key);
    try {
      await fn();
    } catch (err) {
      pushToast({ kind: 'error', title: errorTitle, detail: (err as Error).message });
    } finally {
      setBusyKey((cur) => (cur === key ? null : cur));
    }
  };

  const handleAddMcp = async () => {
    if (!mcpName.trim() || busyKey) return;
    await runAction(
      'add-mcp',
      async () => {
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
      },
      '添加 MCP 服务失败'
    );
  };

  const handleInstallPlugin = async () => {
    if (!pluginTarget.trim() || busyKey) return;
    await runAction(
      'install-plugin',
      async () => {
        await installPlugin(pluginTarget.trim());
        setPluginTarget('');
      },
      '安装插件失败'
    );
  };

  return (
    <ModalShell
      title="MCP 与扩展"
      subtitle="仅通过官方 agy mcp、agy plugin 与 agy agents 命令进行管理"
      onClose={() => setActiveModal(null)}
      headerExtra={
        <button
          type="button"
          disabled={loading}
          onClick={() => void refreshEcosystem()}
          className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)] disabled:opacity-50"
        >
          <RefreshCw className={`h-3 w-3 ${loading ? 'animate-spin' : ''}`} />
          刷新
        </button>
      }
    >
      <div className="mb-4 flex items-center gap-1 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-1">
        {(
          [
            { id: 'mcp', label: `MCP 服务 (${mcpServers.length})`, icon: Plug },
            { id: 'plugins', label: `插件 (${plugins.length})`, icon: Package },
            { id: 'agents', label: `代理 (${agents.length})`, icon: Bot },
          ] as const
        ).map((t) => {
          const Icon = t.icon;
          return (
            <button
              key={t.id}
              type="button"
              onClick={() => setTab(t.id)}
              className={`flex min-w-0 flex-1 items-center justify-center gap-1.5 rounded-lg px-2 py-1.5 text-[12px] font-medium transition ${
                tab === t.id
                  ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                  : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
              }`}
            >
              <Icon className="h-3.5 w-3.5 shrink-0" />
              <span className="truncate">{t.label}</span>
            </button>
          );
        })}
      </div>

      {tab === 'mcp' && (
        <div className="space-y-3">
          {!mcpAvailable ? (
            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-4 text-[12.5px] text-[var(--ink-muted)]">
              当前节点暂不支持 MCP 管理：{mcpReason || 'agy-bridge 或 agy CLI 暂不可用'}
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
                  添加 MCP 服务
                </button>
              </div>

              {showAddMcp && (
                <div className="space-y-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
                  <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
                    <input
                      value={mcpName}
                      onChange={(e) => setMcpName(e.target.value)}
                      {...ime.compositionProps}
                      onKeyDown={(e) => {
                        if (ime.isComposing(e)) return;
                        if (e.key === 'Enter') void handleAddMcp();
                      }}
                      placeholder="服务名称（如 github）"
                      aria-label="MCP 服务名称"
                      className="min-w-0 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 text-[12.5px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
                    />
                    <select
                      value={mcpTransport}
                      onChange={(e) => setMcpTransport(e.target.value as 'stdio' | 'http' | 'sse')}
                      aria-label="传输方式"
                      className="min-w-0 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 text-[12.5px] text-[var(--ink-primary)] focus:outline-none"
                    >
                      <option value="stdio">stdio</option>
                      <option value="http">http</option>
                      <option value="sse">sse</option>
                    </select>
                  </div>
                  {mcpTransport === 'stdio' ? (
                    <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
                      <input
                        value={mcpCommand}
                        onChange={(e) => setMcpCommand(e.target.value)}
                        {...ime.compositionProps}
                        onKeyDown={(e) => {
                          if (ime.isComposing(e)) return;
                          if (e.key === 'Enter') void handleAddMcp();
                        }}
                        placeholder="启动命令（如 npx）"
                        aria-label="启动命令"
                        className="min-w-0 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[12px] text-[var(--ink-primary)] focus:outline-none"
                      />
                      <input
                        value={mcpArgs}
                        onChange={(e) => setMcpArgs(e.target.value)}
                        {...ime.compositionProps}
                        onKeyDown={(e) => {
                          if (ime.isComposing(e)) return;
                          if (e.key === 'Enter') void handleAddMcp();
                        }}
                        placeholder="命令参数（空格分隔）"
                        aria-label="命令参数"
                        className="min-w-0 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[12px] text-[var(--ink-primary)] focus:outline-none"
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
                      placeholder="服务 URL（如 http://127.0.0.1:4120/mcp）"
                      aria-label="服务 URL"
                      className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[12px] text-[var(--ink-primary)] focus:outline-none"
                    />
                  )}
                  <div className="flex justify-end gap-2">
                    <button
                      type="button"
                      onClick={() => setShowAddMcp(false)}
                      className="rounded-lg px-3 py-1 text-[12px] text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)]"
                    >
                      取消
                    </button>
                    <button
                      type="button"
                      disabled={busyKey === 'add-mcp' || !mcpName.trim()}
                      onClick={() => void handleAddMcp()}
                      className="rounded-lg bg-[var(--accent)] px-3 py-1 text-[12px] font-medium text-white hover:bg-[var(--accent-hover)] disabled:opacity-50"
                    >
                      保存 MCP
                    </button>
                  </div>
                </div>
              )}

              <div className="space-y-2">
                {mcpServers.map((srv) => {
                  const rowBusy = busyKey === `mcp:${srv.name}`;
                  return (
                    <div
                      key={srv.name}
                      className="flex items-center justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3.5 py-2.5"
                    >
                      <div className="min-w-0 flex-1">
                        <div className="flex items-center gap-2">
                          <span className="min-w-0 truncate font-mono text-[12.5px] font-semibold text-[var(--ink-primary)]">
                            {srv.name}
                          </span>
                          <span className="shrink-0 rounded bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10.5px] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)]">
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
                          disabled={rowBusy}
                          label={`启用或停用 ${srv.name}`}
                          onChange={(v) =>
                            void runAction(
                              `mcp:${srv.name}`,
                              () => toggleMcpServer(srv.name, v),
                              '切换 MCP 状态失败'
                            )
                          }
                        />
                        <button
                          type="button"
                          disabled={rowBusy}
                          onClick={() =>
                            void runAction(
                              `mcp:${srv.name}`,
                              () => removeMcpServer(srv.name),
                              '移除 MCP 服务失败'
                            )
                          }
                          aria-label={`移除 MCP 服务 ${srv.name}`}
                          title="移除 MCP 服务"
                          className="rounded-lg p-1.5 text-[var(--ink-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)] disabled:opacity-40"
                        >
                          <Trash2 className="h-3.5 w-3.5" />
                        </button>
                      </div>
                    </div>
                  );
                })}
                {mcpServers.length === 0 && (
                  <div className="flex flex-col items-center justify-center gap-1.5 rounded-xl border border-dashed border-[var(--border-subtle)] py-8 text-center">
                    <Plug className="h-5 w-5 text-[var(--ink-faint)]" strokeWidth={1.5} />
                    <div className="text-[12.5px] text-[var(--ink-muted)]">暂未配置 MCP 服务。</div>
                    <div className="text-[11px] text-[var(--ink-faint)]">
                      点击右上角「添加 MCP 服务」以接入工具或数据源
                    </div>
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
              当前节点暂不支持插件管理：{pluginsReason || 'agy-bridge 或 agy CLI 暂不可用'}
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
                  placeholder="输入插件名称或市场 ID（如 cloudflare）…"
                  aria-label="插件名称或市场 ID"
                  className="min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[12.5px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
                />
                <button
                  type="button"
                  disabled={busyKey === 'install-plugin' || !pluginTarget.trim()}
                  onClick={() => void handleInstallPlugin()}
                  className="shrink-0 rounded-lg bg-[var(--ink-primary)] px-3.5 py-1.5 text-[12px] font-medium text-[var(--bg-surface)] hover:opacity-90 disabled:opacity-50"
                >
                  安装
                </button>
              </div>
              <div className="space-y-2">
                {plugins.map((pl) => {
                  const rowBusy = busyKey === `plugin:${pl.name}`;
                  return (
                    <div
                      key={pl.name}
                      className="flex items-start justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3.5 py-2.5"
                    >
                      <div className="min-w-0 flex-1">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="min-w-0 truncate text-[13px] font-semibold text-[var(--ink-primary)]">
                            {pl.name}
                          </span>
                          {pl.version && (
                            <span className="shrink-0 font-mono text-[11px] text-[var(--ink-faint)]">
                              v{pl.version}
                            </span>
                          )}
                          {pl.marketplace && (
                            <span className="shrink-0 rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)]">
                              {pl.marketplace}
                            </span>
                          )}
                        </div>
                        {pl.description && (
                          <p className="mt-1 mb-0 text-[12px] leading-relaxed text-[var(--ink-muted)]">
                            {pl.description}
                          </p>
                        )}
                      </div>
                      <div className="flex shrink-0 items-center gap-2">
                        <ToggleSwitch
                          checked={pl.enabled}
                          disabled={rowBusy}
                          label={`启用或停用 ${pl.name}`}
                          onChange={(v) =>
                            void runAction(
                              `plugin:${pl.name}`,
                              () => togglePlugin(pl.name, v),
                              '切换插件状态失败'
                            )
                          }
                        />
                        <button
                          type="button"
                          disabled={rowBusy}
                          onClick={() =>
                            void runAction(
                              `plugin:${pl.name}`,
                              () => uninstallPlugin(pl.name),
                              '卸载插件失败'
                            )
                          }
                          aria-label={`卸载插件 ${pl.name}`}
                          title="卸载插件"
                          className="rounded-lg p-1.5 text-[var(--ink-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)] disabled:opacity-40"
                        >
                          <Trash2 className="h-3.5 w-3.5" />
                        </button>
                      </div>
                    </div>
                  );
                })}
                {plugins.length === 0 && (
                  <div className="flex flex-col items-center justify-center gap-1.5 rounded-xl border border-dashed border-[var(--border-subtle)] py-8 text-center">
                    <Package className="h-5 w-5 text-[var(--ink-faint)]" strokeWidth={1.5} />
                    <div className="text-[12.5px] text-[var(--ink-muted)]">暂未安装任何插件。</div>
                    <div className="text-[11px] text-[var(--ink-faint)]">
                      可在上方输入插件名称或市场 ID 进行安装
                    </div>
                  </div>
                )}
              </div>
            </>
          )}
        </div>
      )}

      {tab === 'agents' && (
        <div className="space-y-2">
          {!agentsAvailable ? (
            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-4 text-[12.5px] text-[var(--ink-muted)]">
              当前节点暂不支持代理列表：{agentsReason || 'agy-bridge 或 agy CLI 暂不可用'}
            </div>
          ) : agents.length === 0 ? (
            <div className="flex flex-col items-center justify-center gap-1.5 rounded-xl border border-dashed border-[var(--border-subtle)] py-8 text-center">
              <Bot className="h-5 w-5 text-[var(--ink-faint)]" strokeWidth={1.5} />
              <div className="text-[12.5px] text-[var(--ink-muted)]">暂未发现已配置的代理。</div>
              <div className="text-[11px] text-[var(--ink-faint)]">
                通过官方 agy agents 添加或安装相关插件后将在此显示
              </div>
            </div>
          ) : (
            agents.map((ag) => (
              <div
                key={ag.name}
                className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3.5 py-2.5"
              >
                <div className="flex items-center justify-between gap-2">
                  <span className="min-w-0 truncate font-mono text-[12.5px] font-semibold text-[var(--ink-primary)]">
                    {ag.name}
                  </span>
                  {ag.source && (
                    <span className="shrink-0 rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10.5px] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)]">
                      {ag.source}
                    </span>
                  )}
                </div>
                {ag.description && (
                  <p className="mt-1 mb-0 text-[12px] leading-relaxed text-[var(--ink-muted)]">
                    {ag.description}
                  </p>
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
  disabled = false,
}: {
  checked: boolean;
  onChange: (next: boolean) => void;
  label: string;
  disabled?: boolean;
}) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      aria-label={label}
      disabled={disabled}
      onClick={() => onChange(!checked)}
      className={`relative inline-flex h-5 w-9 shrink-0 items-center rounded-full transition-colors disabled:opacity-50 ${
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
