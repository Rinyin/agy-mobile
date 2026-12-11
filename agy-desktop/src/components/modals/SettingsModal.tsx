import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Activity,
  Check,
  Copy,
  Flame,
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
  Volume2,
} from 'lucide-react';
import { BridgeApiError, bridgeClient } from '../../api/bridgeClient';
import { playCue } from '../../lib/soundCue';
import { useAppStore } from '../../state/useAppStore';
import type { DiagnosticsSnapshot, ProxyMode, ThemeMode, WarmPoolStatus } from '../../types/models';
import { formatBytes } from '../../utils/format';
import { ConfirmDialog } from './ConfirmDialog';
import { ModalShell, ToggleSwitch } from './EcosystemModal';
import { SnippetsSection } from './SnippetsSection';

function formatUptimeConcise(seconds: number): string {
  const s = Math.max(0, Math.floor(seconds || 0));
  const days = Math.floor(s / 86400);
  const hours = Math.floor((s % 86400) / 3600);
  const mins = Math.floor((s % 3600) / 60);
  const secs = s % 60;
  if (days > 0) return `${days}天 ${hours}时`;
  if (hours > 0) return `${hours}时 ${mins}分`;
  if (mins > 0) return `${mins}分 ${secs}秒`;
  return `${secs}秒`;
}

function formatDiagProxyMode(mode?: string, enabled?: boolean): string {
  switch (mode) {
    case 'system':
      return enabled === false ? '系统代理（直连）' : '系统代理';
    case 'env':
      return '环境变量代理';
    case 'manual':
      return '手动代理';
    case 'direct':
      return '直连';
    default:
      return mode || '未知';
  }
}

function formatDiagWarmPool(raw: DiagnosticsSnapshot['warm_pool']): string {
  if (!raw || typeof raw !== 'object') return '未上报';
  const wp = raw as Partial<WarmPoolStatus>;
  if (wp.enabled === false) return '未启用';
  if (wp.paused_reason) return `已暂停（${wp.paused_reason}）`;
  const ready = typeof wp.ready_count === 'number' ? wp.ready_count : 0;
  const hardCap = typeof wp.hard_cap === 'number' ? wp.hard_cap : 0;
  const warming = typeof wp.warming_count === 'number' ? wp.warming_count : 0;
  if (hardCap > 0) {
    return warming > 0 ? `就绪 ${ready}/${hardCap}（预热 ${warming}）` : `就绪 ${ready}/${hardCap}`;
  }
  return `就绪 ${ready}`;
}

export function SettingsModal() {
  const preferences = useAppStore((s) => s.preferences);
  const windowsProxy = useAppStore((s) => s.windowsProxy);
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const demoMode = useAppStore((s) => s.demoMode);
  const globalAutoApprove = useAppStore((s) => Boolean(s.globalAutoApproveByServer[s.activeServerId]));
  const soundCueEnabled = useAppStore((s) => s.soundCueEnabled);

  const setActiveModal = useAppStore((s) => s.setActiveModal);
  const setTheme = useAppStore((s) => s.setTheme);
  const setSoundCueEnabled = useAppStore((s) => s.setSoundCueEnabled);
  const updatePreferences = useAppStore((s) => s.updatePreferences);
  const updateProxyConfig = useAppStore((s) => s.updateProxyConfig);
  const reloadProxy = useAppStore((s) => s.reloadProxy);
  const setGlobalAutoApproveAll = useAppStore((s) => s.setGlobalAutoApproveAll);
  const restartLocalBridge = useAppStore((s) => s.restartLocalBridge);
  const removeRemoteServer = useAppStore((s) => s.removeRemoteServer);
  const launchAgyLoginFlow = useAppStore((s) => s.launchAgyLoginFlow);
  const pushToast = useAppStore((s) => s.pushToast);

  const activeServer = servers.find((s) => s.id === activeServerId) ?? servers[0];
  const localServer = servers.find((s) => s.isLocal);
  const remoteServers = servers.filter((s) => !s.isLocal);
  const proxy = activeServer?.proxyStatus;
  const warmPool = activeServer?.info?.warm_pool;

  const [proxyMode, setProxyMode] = useState<ProxyMode>(proxy?.mode ?? 'system');
  const [manualUrl, setManualUrl] = useState(
    proxy?.manual_url ?? proxy?.https_proxy ?? 'http://127.0.0.1:7897'
  );
  const [manualNoProxy, setManualNoProxy] = useState(
    proxy?.manual_no_proxy ?? proxy?.no_proxy ?? 'localhost,127.0.0.1,::1'
  );
  const [manualUrlDirty, setManualUrlDirty] = useState(false);
  const [savingProxy, setSavingProxy] = useState(false);
  const [confirmAutoApprove, setConfirmAutoApprove] = useState(false);
  const [togglingAutoApprove, setTogglingAutoApprove] = useState(false);
  const manualHasCredentials = Boolean(proxy?.manual_has_credentials);

  const [diagnostics, setDiagnostics] = useState<DiagnosticsSnapshot | null>(null);
  const [diagLoading, setDiagLoading] = useState(false);
  const [diagStatus, setDiagStatus] = useState<'idle' | 'ok' | 'unsupported' | 'demo' | 'error'>('idle');
  const [diagError, setDiagError] = useState<string | null>(null);
  const [diagCopied, setDiagCopied] = useState(false);
  const diagReqIdRef = useRef(0);
  const diagCopyTimerRef = useRef<number | null>(null);

  const loadDiagnostics = useCallback(async () => {
    const reqId = ++diagReqIdRef.current;
    if (demoMode) {
      setDiagnostics(null);
      setDiagStatus('demo');
      setDiagError(null);
      setDiagLoading(false);
      return;
    }
    if (!activeServer?.baseUrl) {
      setDiagnostics(null);
      setDiagStatus('error');
      setDiagError('当前未连接到可用节点。');
      setDiagLoading(false);
      return;
    }
    setDiagLoading(true);
    setDiagError(null);
    try {
      const snap = await bridgeClient.getDiagnostics({
        id: activeServer.id,
        baseUrl: activeServer.baseUrl,
        token: activeServer.token,
        bypassProxy: activeServer.bypassProxy,
      });
      if (reqId !== diagReqIdRef.current) return;
      setDiagnostics(snap);
      setDiagStatus('ok');
    } catch (err) {
      if (reqId !== diagReqIdRef.current) return;
      setDiagnostics(null);
      const status =
        err instanceof BridgeApiError
          ? err.status
          : typeof (err as { status?: unknown })?.status === 'number'
            ? (err as { status: number }).status
            : 0;
      if (status === 404 || status === 405 || status === 501) {
        setDiagStatus('unsupported');
        setDiagError(null);
      } else {
        setDiagStatus('error');
        setDiagError((err as Error)?.message || '获取诊断信息失败');
      }
    } finally {
      if (reqId === diagReqIdRef.current) {
        setDiagLoading(false);
      }
    }
  }, [activeServer?.id, activeServer?.baseUrl, activeServer?.token, activeServer?.bypassProxy, demoMode]);

  useEffect(() => {
    void loadDiagnostics();
  }, [loadDiagnostics]);

  useEffect(() => {
    return () => {
      if (diagCopyTimerRef.current !== null) {
        window.clearTimeout(diagCopyTimerRef.current);
      }
    };
  }, []);

  const handleCopyDiagnostics = async () => {
    if (!diagnostics) return;
    try {
      await navigator.clipboard.writeText(JSON.stringify(diagnostics, null, 2));
      setDiagCopied(true);
      if (diagCopyTimerRef.current !== null) {
        window.clearTimeout(diagCopyTimerRef.current);
      }
      diagCopyTimerRef.current = window.setTimeout(() => setDiagCopied(false), 1800);
      pushToast({ kind: 'success', title: '已复制系统诊断 JSON' });
    } catch {
      pushToast({ kind: 'error', title: '复制诊断信息失败' });
    }
  };

  useEffect(() => {
    if (proxy) {
      setProxyMode(proxy.mode);
      if (proxy.manual_url !== undefined && (proxy.manual_url || proxy.manual_has_credentials)) {
        setManualUrl(proxy.manual_url);
        setManualUrlDirty(false);
      }
      if (proxy.manual_no_proxy !== undefined) setManualNoProxy(proxy.manual_no_proxy);
    }
  }, [proxy]);

  const handleSaveProxy = async () => {
    setSavingProxy(true);
    try {
      const trimmedUrl = manualUrl.trim();
      const effectiveManualUrl =
        proxyMode === 'manual'
          ? !manualUrlDirty && manualHasCredentials && proxy?.manual_url
            ? proxy.manual_url
            : trimmedUrl
          : undefined;
      await updateProxyConfig({
        mode: proxyMode,
        manual_url: effectiveManualUrl,
        manual_no_proxy: proxyMode === 'manual' ? manualNoProxy.trim() : undefined,
        apply_now: true,
      });
      setManualUrlDirty(false);
    } finally {
      setSavingProxy(false);
    }
  };

  const handleConfirmAutoApprove = async () => {
    setTogglingAutoApprove(true);
    try {
      await setGlobalAutoApproveAll(true);
      setConfirmAutoApprove(false);
    } finally {
      setTogglingAutoApprove(false);
    }
  };

  return (
    <>
      <ModalShell
        title="Tern 设置"
        subtitle="代理同步、外观主题、本地 Bridge、预热池与远程节点管理"
        onClose={() => setActiveModal(null)}
        maxWidth="max-w-2xl"
      >
        <div className="space-y-6">
          {/* 1. System Proxy Auto-Injection */}
          <section className="space-y-3">
            <div className="flex items-center justify-between">
              <div className="flex items-center gap-2 text-[13px] font-semibold text-[var(--ink-primary)]">
                <Globe className="h-4 w-4 text-[var(--accent)]" />
                <span>代理同步（无需 TUN 模式）</span>
              </div>
              <button
                type="button"
                onClick={() => void reloadProxy(true)}
                className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]"
              >
                <RefreshCw className="h-3 w-3" />
                立即重载代理
              </button>
            </div>

            <div className="grid grid-cols-2 gap-2 sm:grid-cols-4">
              {(
                [
                  { id: 'system', title: '系统代理', desc: '自动跟随 WinINET 与 PAC' },
                  { id: 'env', title: '环境变量代理', desc: '继承 HTTP_PROXY / HTTPS_PROXY' },
                  { id: 'manual', title: '手动代理', desc: '自定义 HTTP/SOCKS 地址' },
                  { id: 'direct', title: '直连', desc: '清除并跳过代理环境变量' },
                ] as const
              ).map((opt) => (
                <button
                  key={opt.id}
                  type="button"
                  data-testid={`proxy-mode-${opt.id}`}
                  aria-pressed={proxyMode === opt.id}
                  onClick={() => setProxyMode(opt.id)}
                  className={`rounded-xl border p-2.5 text-left transition ${
                    proxyMode === opt.id
                      ? 'border-[var(--accent)] bg-[var(--accent-soft)]'
                      : 'border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] hover:border-[var(--border-strong)]'
                  }`}
                >
                  <div className="text-[12px] font-semibold text-[var(--ink-primary)]">
                    {opt.title}
                  </div>
                  <div className="mt-0.5 text-[10.5px] leading-snug text-[var(--ink-muted)]">
                    {opt.desc}
                  </div>
                </button>
              ))}
            </div>

            {proxyMode === 'env' && (
              <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-2 text-[11.5px] text-[var(--ink-muted)]">
                直接复用宿主机进程环境变量中的{' '}
                <code className="font-mono text-[11px] text-[var(--ink-primary)]">HTTP_PROXY</code> /{' '}
                <code className="font-mono text-[11px] text-[var(--ink-primary)]">HTTPS_PROXY</code> /{' '}
                <code className="font-mono text-[11px] text-[var(--ink-primary)]">NO_PROXY</code>，适合 Linux 远程 Bridge 或自定义代理脚本。
              </div>
            )}

            {proxyMode === 'manual' && (
              <div className="grid grid-cols-2 gap-2.5">
                <label className="block text-[11.5px] text-[var(--ink-muted)]">
                  代理地址
                  <input
                    value={manualUrl}
                    onChange={(e) => {
                      setManualUrl(e.target.value);
                      setManualUrlDirty(true);
                    }}
                    placeholder="http://127.0.0.1:7897"
                    className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1.5 font-mono text-[12px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
                  />
                  {manualHasCredentials && (
                    <span
                      data-testid="proxy-credentials-hint"
                      className="mt-1 block text-[10.5px] leading-snug text-[var(--ink-faint)]"
                    >
                      密码已隐藏，留空修改或保持不变即可保留原凭据
                    </span>
                  )}
                </label>
                <label className="block text-[11.5px] text-[var(--ink-muted)]">
                  NO_PROXY 绕过列表
                  <input
                    value={manualNoProxy}
                    onChange={(e) => setManualNoProxy(e.target.value)}
                    placeholder="localhost,127.0.0.1,::1"
                    className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1.5 font-mono text-[12px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
                  />
                </label>
              </div>
            )}

            {windowsProxy && activeServer?.isLocal ? (
              <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3 text-[11.5px] text-[var(--ink-secondary)]">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span>
                    已检测 WinINET（{windowsProxy.source || '注册表'}）：{' '}
                    <code className="rounded bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[11px]">
                      {windowsProxy.enabled
                        ? windowsProxy.resolved_https || windowsProxy.server || 'PAC'
                        : '已关闭（直连）'}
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
            ) : proxy ? (
              <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3 text-[11.5px] text-[var(--ink-secondary)]">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span>
                    当前节点代理 ({proxy.source || proxy.mode}):{' '}
                    <code className="rounded bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[11px]">
                      {proxy.enabled
                        ? proxy.https_proxy || proxy.http_proxy || proxy.all_proxy || proxy.mode
                        : '直连'}
                    </code>
                  </span>
                  {proxy.reload_pending && (
                    <span className="rounded-full bg-[var(--warn-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--warn)]">
                      待当前对话结束后重载
                    </span>
                  )}
                </div>
                {proxy.no_proxy && (
                  <div className="mt-1 truncate font-mono text-[10.5px] text-[var(--ink-faint)]">
                    NO_PROXY: {proxy.no_proxy}
                  </div>
                )}
              </div>
            ) : null}

            <div className="flex justify-end">
              <button
                type="button"
                disabled={savingProxy}
                onClick={() => void handleSaveProxy()}
                className="rounded-lg bg-[var(--ink-primary)] px-3.5 py-1.5 text-[12px] font-medium text-[var(--bg-surface)] hover:opacity-90 disabled:opacity-50"
              >
                {savingProxy ? '正在应用…' : '应用代理设置'}
              </button>
            </div>
          </section>

          {/* 2. Appearance */}
          <section className="space-y-2.5 border-t border-[var(--border-subtle)] pt-5">
            <div className="text-[13px] font-semibold text-[var(--ink-primary)]">外观主题</div>
            <div className="grid grid-cols-3 gap-2">
              {(
                [
                  { id: 'system', label: '跟随系统', icon: Laptop },
                  { id: 'light', label: '浅色主题', icon: Sun },
                  { id: 'dark', label: '深色主题', icon: Moon },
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

          {/* 3. Local Bridge, Warm Pool & Remote Access */}
          <section className="space-y-3 border-t border-[var(--border-subtle)] pt-5">
            <div className="flex items-center justify-between">
              <div className="text-[13px] font-semibold text-[var(--ink-primary)]">
                本地 Bridge 与移动配对
              </div>
              <div className="flex items-center gap-1.5">
                <button
                  type="button"
                  onClick={() => setActiveModal('pairing-qr')}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)]"
                >
                  <QrCode className="h-3.5 w-3.5" />
                  配对二维码
                </button>
                <button
                  type="button"
                  onClick={() => void restartLocalBridge()}
                  className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]"
                >
                  <RotateCw className="h-3 w-3" />
                  重启 Bridge
                </button>
              </div>
            </div>

            {localServer && (
              <div className="grid grid-cols-2 gap-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3 text-[12px]">
                <div>
                  <div className="text-[10.5px] uppercase tracking-wider text-[var(--ink-faint)]">
                    本地回环通道（Loopback）
                  </div>
                  <div className="mt-0.5 font-mono text-[11.5px] text-[var(--ink-primary)]">
                    {localServer.baseUrl}
                  </div>
                </div>
                <div>
                  <div className="text-[10.5px] uppercase tracking-wider text-[var(--ink-faint)]">
                    私网 LAN / Tailscale 直连地址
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

            {warmPool && (
              <div
                data-testid="settings-warm-pool-card"
                className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3"
              >
                <div className="flex items-center justify-between gap-2">
                  <div className="flex items-center gap-1.5 text-[12px] font-semibold text-[var(--ink-primary)]">
                    <Flame className="h-3.5 w-3.5 text-[var(--accent)]" />
                    <span>ACP 预热池</span>
                  </div>
                  <span
                    className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium ${
                      !warmPool.enabled
                        ? 'bg-[var(--bg-surface)] text-[var(--ink-faint)]'
                        : warmPool.paused_reason
                          ? 'bg-[var(--warn-soft)] text-[var(--warn)]'
                          : 'bg-[var(--ok-soft)] text-[var(--ok)]'
                    }`}
                  >
                    {!warmPool.enabled
                      ? '未启用'
                      : warmPool.paused_reason
                        ? `已暂停: ${warmPool.paused_reason}`
                        : `就绪 ${warmPool.ready_count} / 上限 ${warmPool.hard_cap}`}
                  </span>
                </div>
                {warmPool.enabled && (
                  <div className="mt-2 grid grid-cols-4 gap-2 text-center font-mono text-[11px]">
                    <div className="rounded-lg bg-[var(--bg-surface)] px-2 py-1.5">
                      <div className="text-[10px] text-[var(--ink-faint)]">就绪</div>
                      <div className="font-semibold text-[var(--ink-primary)]">{warmPool.ready_count}</div>
                    </div>
                    <div className="rounded-lg bg-[var(--bg-surface)] px-2 py-1.5">
                      <div className="text-[10px] text-[var(--ink-faint)]">预热中</div>
                      <div className="font-semibold text-[var(--ink-primary)]">{warmPool.warming_count}</div>
                    </div>
                    <div className="rounded-lg bg-[var(--bg-surface)] px-2 py-1.5">
                      <div className="text-[10px] text-[var(--ink-faint)]">命中</div>
                      <div className="font-semibold text-[var(--ok)]">
                        {warmPool.hits + warmPool.inflight_hits}
                      </div>
                    </div>
                    <div className="rounded-lg bg-[var(--bg-surface)] px-2 py-1.5">
                      <div className="text-[10px] text-[var(--ink-faint)]">未命中</div>
                      <div className="font-semibold text-[var(--ink-secondary)]">{warmPool.misses}</div>
                    </div>
                  </div>
                )}
              </div>
            )}

            <div
              data-testid="settings-diagnostics-card"
              className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3"
            >
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex items-center gap-1.5 text-[12px] font-semibold text-[var(--ink-primary)]">
                  <Activity className="h-3.5 w-3.5 text-[var(--accent)]" />
                  <span>系统诊断</span>
                </div>
                <div className="flex items-center gap-1.5">
                  <button
                    type="button"
                    disabled={diagLoading}
                    onClick={() => void loadDiagnostics()}
                    className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 text-[11px] font-medium text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)] disabled:opacity-50"
                  >
                    <RefreshCw className={`h-3 w-3 ${diagLoading ? 'animate-spin' : ''}`} />
                    <span>刷新</span>
                  </button>
                  <button
                    type="button"
                    disabled={!diagnostics}
                    onClick={() => void handleCopyDiagnostics()}
                    className="inline-flex items-center gap-1 rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2 py-0.5 text-[11px] font-medium text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)] disabled:opacity-45"
                  >
                    {diagCopied ? <Check className="h-3 w-3 text-[var(--ok)]" /> : <Copy className="h-3 w-3" />}
                    <span>{diagCopied ? '已复制' : '复制诊断信息'}</span>
                  </button>
                </div>
              </div>

              {diagStatus === 'demo' ? (
                <div className="mt-2 text-[11.5px] text-[var(--ink-muted)]">
                  演示模式下不采集实时 Bridge 诊断数据，连接真实 agy-bridge 后可查看。
                </div>
              ) : diagStatus === 'unsupported' ? (
                <div className="mt-2 text-[11.5px] text-[var(--ink-muted)]">
                  当前连接的 agy-bridge 版本较旧，暂不支持 <code className="font-mono">/api/v1/diagnostics</code> 接口。
                </div>
              ) : diagStatus === 'error' ? (
                <div className="mt-2 text-[11.5px] text-[var(--ink-muted)]">
                  暂无法读取诊断快照：{diagError || '请稍后重试'}
                </div>
              ) : !diagnostics ? (
                <div className="mt-2 text-[11.5px] text-[var(--ink-muted)]">
                  {diagLoading ? '正在加载系统诊断…' : '暂无诊断快照。'}
                </div>
              ) : (
                <div className="mt-2.5 grid grid-cols-2 gap-2 text-[11px] sm:grid-cols-3">
                  <div className="min-w-0 rounded-lg bg-[var(--bg-surface)] px-2.5 py-1.5">
                    <div className="text-[10px] text-[var(--ink-faint)]">Bridge 版本</div>
                    <div
                      title={`${diagnostics.bridge_version} (${diagnostics.os}/${diagnostics.arch} · ${diagnostics.go_version})`}
                      className="mt-0.5 truncate font-mono font-semibold text-[var(--ink-primary)]"
                    >
                      {diagnostics.bridge_version || '未知'}
                    </div>
                  </div>
                  <div className="min-w-0 rounded-lg bg-[var(--bg-surface)] px-2.5 py-1.5">
                    <div className="text-[10px] text-[var(--ink-faint)]">运行状态</div>
                    <div
                      className={`mt-0.5 truncate font-semibold ${
                        diagnostics.agy_ready ? 'text-[var(--ok)]' : 'text-[var(--warn)]'
                      }`}
                    >
                      {diagnostics.agy_ready ? 'agy 就绪' : 'agy 启动中'}
                    </div>
                  </div>
                  <div className="min-w-0 rounded-lg bg-[var(--bg-surface)] px-2.5 py-1.5">
                    <div className="text-[10px] text-[var(--ink-faint)]">运行时长</div>
                    <div className="mt-0.5 truncate font-mono tabular-nums font-semibold text-[var(--ink-primary)]">
                      {formatUptimeConcise(diagnostics.uptime_sec)}
                    </div>
                  </div>
                  <div className="min-w-0 rounded-lg bg-[var(--bg-surface)] px-2.5 py-1.5">
                    <div className="text-[10px] text-[var(--ink-faint)]">数据库纪元</div>
                    <div
                      title={diagnostics.db_epoch || ''}
                      className="mt-0.5 truncate font-mono text-[var(--ink-primary)]"
                    >
                      {diagnostics.db_epoch ? diagnostics.db_epoch.slice(0, 8) : '—'}
                    </div>
                  </div>
                  <div className="min-w-0 rounded-lg bg-[var(--bg-surface)] px-2.5 py-1.5">
                    <div className="text-[10px] text-[var(--ink-faint)]">预热池摘要</div>
                    <div className="mt-0.5 truncate text-[var(--ink-primary)]">
                      {formatDiagWarmPool(diagnostics.warm_pool)}
                    </div>
                  </div>
                  <div className="min-w-0 rounded-lg bg-[var(--bg-surface)] px-2.5 py-1.5">
                    <div className="text-[10px] text-[var(--ink-faint)]">代理模式（已脱敏）</div>
                    <div
                      title={
                        diagnostics.proxy?.https_proxy ||
                        diagnostics.proxy?.http_proxy ||
                        diagnostics.proxy?.manual_url ||
                        ''
                      }
                      className="mt-0.5 truncate text-[var(--ink-primary)]"
                    >
                      {formatDiagProxyMode(diagnostics.proxy?.mode, diagnostics.proxy?.enabled)}
                    </div>
                  </div>
                  <div className="min-w-0 rounded-lg bg-[var(--bg-surface)] px-2.5 py-1.5">
                    <div className="text-[10px] text-[var(--ink-faint)]">SQLite / WAL</div>
                    <div className="mt-0.5 truncate font-mono tabular-nums text-[var(--ink-primary)]">
                      {diagnostics.sqlite
                        ? `${formatBytes(diagnostics.sqlite.db_bytes)} / ${formatBytes(diagnostics.sqlite.wal_bytes)}`
                        : '—'}
                    </div>
                  </div>
                  <div className="min-w-0 rounded-lg bg-[var(--bg-surface)] px-2.5 py-1.5">
                    <div className="text-[10px] text-[var(--ink-faint)]">WS 连接数</div>
                    <div className="mt-0.5 truncate font-mono tabular-nums font-semibold text-[var(--ink-primary)]">
                      {diagnostics.ws_clients}
                    </div>
                  </div>
                  <div className="min-w-0 rounded-lg bg-[var(--bg-surface)] px-2.5 py-1.5">
                    <div className="text-[10px] text-[var(--ink-faint)]">会话 / 事件 / 待审批</div>
                    <div className="mt-0.5 truncate font-mono tabular-nums text-[var(--ink-primary)]">
                      {diagnostics.sqlite
                        ? `${diagnostics.sqlite.session_count} / ${diagnostics.sqlite.event_count} / ${diagnostics.sqlite.pending_permissions}`
                        : '—'}
                    </div>
                  </div>
                </div>
              )}

              <div className="mt-2 text-[10.5px] text-[var(--ink-faint)]">
                已自动脱敏，不含令牌、代理密码或凭据信息
              </div>
            </div>

            {remoteServers.length > 0 && (
              <div className="space-y-1.5">
                <div className="text-[11.5px] font-medium text-[var(--ink-muted)]">
                  已保存的远程节点 ({remoteServers.length})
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
                          直连 · 无代理
                        </span>
                      </div>
                      <div className="truncate font-mono text-[11px] text-[var(--ink-muted)]">
                        {srv.baseUrl}
                      </div>
                    </div>
                    <button
                      type="button"
                      aria-label={`移除远程节点 ${srv.name}`}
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
            <div className="text-[13px] font-semibold text-[var(--ink-primary)]">桌面端行为与权限</div>
            <div className="space-y-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3">
              <div className="flex items-center justify-between">
                <div>
                  <div className="text-[12.5px] font-medium text-[var(--ink-primary)]">
                    关闭窗口时最小化到系统托盘
                  </div>
                  <div className="text-[11px] text-[var(--ink-muted)]">
                    保持本地 Bridge 与远程任务通知在后台持续运行
                  </div>
                </div>
                <ToggleSwitch
                  checked={preferences.close_to_tray}
                  label="关闭窗口时最小化到系统托盘"
                  onChange={(v) => void updatePreferences({ close_to_tray: v })}
                />
              </div>
              <div className="flex items-center justify-between border-t border-[var(--border-subtle)] pt-2">
                <div>
                  <div className="text-[12.5px] font-medium text-[var(--ink-primary)]">
                    开机自启动
                  </div>
                  <div className="text-[11px] text-[var(--ink-muted)]">
                    登录 Windows 时静默启动 Tern
                  </div>
                </div>
                <ToggleSwitch
                  checked={preferences.launch_at_login}
                  label="开机自启动"
                  onChange={(v) => void updatePreferences({ launch_at_login: v })}
                />
              </div>
              <div className="flex items-center justify-between border-t border-[var(--border-subtle)] pt-2">
                <div className="pr-3">
                  <div className="text-[12.5px] font-medium text-[var(--ink-primary)]">
                    后台任务提示音
                  </div>
                  <div className="text-[11px] text-[var(--ink-muted)]">
                    后台对话完成、失败或收到权限审批请求时播放轻柔提示音
                  </div>
                </div>
                <div className="flex shrink-0 items-center gap-2">
                  <button
                    type="button"
                    data-testid="test-sound-cue-btn"
                    onClick={() => playCue('completed', { enabled: true })}
                    title="试听提示音"
                    className="inline-flex items-center gap-1 whitespace-nowrap rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                  >
                    <Volume2 className="h-3 w-3" />
                    <span>试听</span>
                  </button>
                  <ToggleSwitch
                    checked={soundCueEnabled}
                    label="后台任务提示音"
                    onChange={(v) => setSoundCueEnabled(v)}
                  />
                </div>
              </div>
              <div className="flex items-center justify-between border-t border-[var(--border-subtle)] pt-2">
                <div className="pr-3">
                  <div className="flex items-center gap-1.5 text-[12.5px] font-medium text-[var(--ink-primary)]">
                    <span>全局自动批准全部权限</span>
                    {globalAutoApprove && (
                      <span className="rounded-full bg-[var(--warn-soft)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--warn)]">
                        免审批已开启
                      </span>
                    )}
                  </div>
                  <div className="text-[11px] text-[var(--ink-muted)]">
                    自动放行此 Bridge 下所有对话的文件修改与终端命令（高风险操作不再弹窗询问）
                  </div>
                </div>
                <ToggleSwitch
                  checked={globalAutoApprove}
                  label="全局自动批准全部权限"
                  onChange={(v) => {
                    if (v) {
                      setConfirmAutoApprove(true);
                    } else {
                      void setGlobalAutoApproveAll(false);
                    }
                  }}
                />
              </div>
            </div>
          </section>

          {/* 4.5 Prompt Snippets Manager */}
          <SnippetsSection />

          {/* 5. Keyboard Shortcuts & ToS Compliance */}
          <section className="grid grid-cols-1 gap-3 border-t border-[var(--border-subtle)] pt-5 md:grid-cols-2">
            <div className="flex flex-col justify-between rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
              <div>
                <div className="mb-2 flex items-center gap-1.5 text-[12px] font-semibold text-[var(--ink-primary)]">
                  <Keyboard className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
                  <span>快捷键</span>
                </div>
                <ul className="m-0 list-none space-y-1 p-0 text-[11.5px] text-[var(--ink-secondary)]">
                  <li className="flex justify-between">
                    <span>命令面板 / 快速打开文件</span>
                    <kbd className="rounded bg-[var(--bg-surface)] px-1.5 font-mono text-[10.5px]">
                      Ctrl K / P
                    </kbd>
                  </li>
                  <li className="flex justify-between">
                    <span>新建对话</span>
                    <kbd className="rounded bg-[var(--bg-surface)] px-1.5 font-mono text-[10.5px]">
                      Ctrl N
                    </kbd>
                  </li>
                  <li className="flex justify-between">
                    <span>切换交互式终端</span>
                    <kbd className="rounded bg-[var(--bg-surface)] px-1.5 font-mono text-[10.5px]">
                      Ctrl `
                    </kbd>
                  </li>
                  <li className="flex justify-between">
                    <span>停止当前生成</span>
                    <kbd className="rounded bg-[var(--bg-surface)] px-1.5 font-mono text-[10.5px]">
                      Esc Esc
                    </kbd>
                  </li>
                </ul>
              </div>
              <button
                type="button"
                onClick={() => setActiveModal('shortcuts')}
                className="mt-3 inline-flex items-center justify-center gap-1.5 rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
              >
                <Keyboard className="h-3.5 w-3.5" />
                <span>查看全部快捷键 (?)</span>
              </button>
            </div>

            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
              <div className="mb-1.5 flex items-center gap-1.5 text-[12px] font-semibold text-[var(--ink-primary)]">
                <ShieldCheck className="h-3.5 w-3.5 text-[var(--ok)]" />
                <span>官方 agy 合规声明</span>
              </div>
              <p className="m-0 text-[11.5px] leading-relaxed text-[var(--ink-muted)]">
                Tern 严格通过标准 ACP 协议调用未修改的官方 <code className="font-mono">agy</code>{' '}
                CLI，绝不读取、缓存或转发 <code className="font-mono">~/.gemini</code> 认证凭据。
              </p>
              <button
                type="button"
                onClick={() => void launchAgyLoginFlow()}
                className="mt-2.5 inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)]"
              >
                <KeyRound className="h-3.5 w-3.5" />
                启动 agy acp --login
              </button>
            </div>
          </section>
        </div>
      </ModalShell>

      <ConfirmDialog
        open={confirmAutoApprove}
        title="确认开启全局自动批准权限？"
        description="开启后，此 Bridge 下的所有对话将自动批准文件编辑和终端命令，不再弹窗提示高风险操作。你随时可以在此关闭。"
        confirmLabel="开启全局免审批"
        destructive
        busy={togglingAutoApprove}
        onCancel={() => setConfirmAutoApprove(false)}
        onConfirm={handleConfirmAutoApprove}
      />
    </>
  );
}
