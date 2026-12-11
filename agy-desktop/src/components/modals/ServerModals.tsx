import { useEffect, useRef, useState } from 'react';
import jsQR from 'jsqr';
import QRCode from 'qrcode';
import {
  Check,
  Copy,
  FolderPlus,
  GitFork,
  Loader2,
  Plus,
  QrCode,
  RotateCw,
  Shield,
  Upload,
  X,
} from 'lucide-react';
import * as tauri from '../../api/tauri';
import { useImeComposition } from '../../lib/ime';
import { normalizeProjectTarget, projectKey, useAppStore } from '../../state/useAppStore';
import {
  buildPairingUri,
  classifyEndpointKind,
  isForbiddenGeminiPath,
  normalizeBaseUrl,
  parsePairingUri,
} from '../../utils/pairing';
import type { ProjectSummary, WorktreeInfo } from '../../types/models';
import { ModalShell, ToggleSwitch } from './EcosystemModal';

const EMPTY_PROJECTS: ProjectSummary[] = [];
const EMPTY_WORKTREES: WorktreeInfo[] = [];

export function AddRemoteServerModal() {
  const setActiveModal = useAppStore((s) => s.setActiveModal);
  const addRemoteServer = useAppStore((s) => s.addRemoteServer);

  const [pairingUri, setPairingUri] = useState('');
  const [name, setName] = useState('');
  const [url, setUrl] = useState('');
  const [token, setToken] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  const fileInputRef = useRef<HTMLInputElement>(null);

  const applyPairingText = (raw: string) => {
    setPairingUri(raw);
    if (!raw.trim()) {
      setError(null);
      return;
    }
    const parsed = parsePairingUri(raw);
    if (parsed.ok) {
      setName(parsed.value.name);
      setUrl(parsed.value.baseUrl);
      setToken(parsed.value.token);
      setError(null);
    } else {
      setError(parsed.error);
    }
  };

  const handleQrImageUpload = async (file: File) => {
    setError(null);
    try {
      const bitmap = await createImageBitmap(file);
      const canvas = document.createElement('canvas');
      canvas.width = bitmap.width;
      canvas.height = bitmap.height;
      const ctx = canvas.getContext('2d');
      if (!ctx) throw new Error('画布初始化失败');
      ctx.drawImage(bitmap, 0, 0);
      const imgData = ctx.getImageData(0, 0, canvas.width, canvas.height);
      const decoded = jsQR(imgData.data, imgData.width, imgData.height);
      if (!decoded?.data) {
        setError('未能从上传的图片中识别出有效的 QR 二维码。');
        return;
      }
      applyPairingText(decoded.data);
    } catch (err) {
      setError(`读取 QR 图片失败：${(err as Error).message}`);
    }
  };

  const handleSave = async () => {
    const norm = normalizeBaseUrl(url);
    if (!norm.ok) {
      setError(norm.error);
      return;
    }
    if (!token.trim()) {
      setError('请填写 Bearer 令牌。');
      return;
    }
    setSubmitting(true);
    setError(null);
    try {
      await addRemoteServer({
        name: name.trim() || new URL(norm.value).hostname,
        url: norm.value,
        token: token.trim(),
        bypass_proxy: true,
      });
    } catch (err) {
      setError((err as Error).message);
      setSubmitting(false);
    }
  };

  return (
    <ModalShell
      title="添加远端设备"
      subtitle="通过 Tailscale 或私有 LAN 将 Tern 连接到 Linux、macOS 或 Windows 上的 agy-bridge"
      onClose={() => setActiveModal(null)}
      maxWidth="max-w-lg"
    >
      <div className="space-y-4">
        {/* Quick Pairing URI or QR Image Upload */}
        <div className="space-y-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
          <div className="flex items-center justify-between gap-2">
            <span className="text-[12px] font-semibold text-[var(--ink-primary)]">
              粘贴配对 URI 或上传 QR 图片
            </span>
            <input
              ref={fileInputRef}
              type="file"
              accept="image/*"
              className="hidden"
              onChange={(e) => {
                const f = e.target.files?.[0];
                if (f) void handleQrImageUpload(f);
                e.target.value = '';
              }}
            />
            <button
              type="button"
              onClick={() => fileInputRef.current?.click()}
              className="inline-flex shrink-0 items-center gap-1 rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)]"
            >
              <Upload className="h-3 w-3" />
              上传 QR 图片
            </button>
          </div>
          <input
            value={pairingUri}
            onChange={(e) => applyPairingText(e.target.value)}
            placeholder="agybridge://v1/pair?name=ubuntu-gpu&url=http%3A%2F%2F100.64.0.10%3A8787&token=..."
            aria-label="配对 URI"
            className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[11.5px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
          />
        </div>

        {/* Manual Fields */}
        <div className="space-y-2.5">
          <label className="block text-[11.5px] font-medium text-[var(--ink-secondary)]">
            显示名称
            <input
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder="ubuntu-dev-01"
              className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[12.5px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
            />
          </label>
          <label className="block text-[11.5px] font-medium text-[var(--ink-secondary)]">
            Bridge URL
            <input
              value={url}
              onChange={(e) => setUrl(e.target.value)}
              placeholder="http://100.64.0.10:8787"
              className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 font-mono text-[12px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
            />
          </label>
          <label className="block text-[11.5px] font-medium text-[var(--ink-secondary)]">
            Bearer 令牌
            <input
              type="password"
              value={token}
              onChange={(e) => setToken(e.target.value)}
              placeholder="agyb_..."
              className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 font-mono text-[12px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
            />
          </label>

          <div className="flex items-center justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-2">
            <div className="min-w-0">
              <div className="text-[12px] font-medium text-[var(--ink-primary)]">
                直连 · 不走系统代理（强制）
              </div>
              <div className="text-[11px] leading-snug text-[var(--ink-muted)]">
                远端控制 HTTP 与 WebSocket 始终经由 LAN / Tailscale 直连，不受 Windows 系统 Proxy 拦截
              </div>
            </div>
            <span className="shrink-0 rounded-full border border-[var(--ok)]/30 bg-[var(--ok)]/10 px-2 py-0.5 text-[10.5px] font-medium text-[var(--ok)]">
              直连
            </span>
          </div>
        </div>

        {error && (
          <div className="rounded-lg border border-[var(--danger)]/35 bg-[var(--danger-soft)] px-3 py-2 text-[12px] text-[var(--danger)]">
            {error}
          </div>
        )}

        <div className="flex justify-end gap-2 pt-1">
          <button
            type="button"
            onClick={() => setActiveModal(null)}
            className="rounded-lg px-3 py-1.5 text-[12.5px] text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)]"
          >
            取消
          </button>
          <button
            type="button"
            disabled={submitting}
            onClick={() => void handleSave()}
            className="rounded-lg bg-[var(--ink-primary)] px-4 py-1.5 text-[12.5px] font-medium text-[var(--bg-surface)] hover:opacity-90 disabled:opacity-50"
          >
            {submitting ? '正在连接…' : '连接设备'}
          </button>
        </div>
      </div>
    </ModalShell>
  );
}

export function PairingQrModal() {
  const servers = useAppStore((s) => s.servers);
  const setActiveModal = useAppStore((s) => s.setActiveModal);
  const rotateLocalToken = useAppStore((s) => s.rotateLocalToken);

  const localServer = servers.find((s) => s.isLocal);
  const candidateUrls = Array.from(
    new Set(
      [...(localServer?.remoteUrls ?? []), localServer?.remoteUrl].filter((u): u is string =>
        Boolean(u && u.trim())
      )
    )
  );
  const [selectedUrl, setSelectedUrl] = useState<string>(candidateUrls[0] ?? '');

  useEffect(() => {
    if (candidateUrls.length === 0) {
      setSelectedUrl('');
      return;
    }
    if (!selectedUrl || !candidateUrls.includes(selectedUrl)) {
      setSelectedUrl(candidateUrls[0]);
    }
  }, [candidateUrls.join('|')]);

  const activeEndpoint = selectedUrl || localServer?.remoteUrl || '';
  const serverDisplayName =
    localServer?.info?.server_name ||
    localServer?.name
      .replace(/^This PC \((.+)\)$/, '$1')
      .replace(/^此电脑（(.+)）$/, '$1') ||
    'Tern-PC';
  const uri =
    activeEndpoint && localServer?.token
      ? buildPairingUri(serverDisplayName, activeEndpoint, localServer.token)
      : localServer?.pairingUri ?? '';

  const [svgMarkup, setSvgMarkup] = useState('');
  const [copied, setCopied] = useState(false);
  const [rotating, setRotating] = useState(false);
  const copyTimerRef = useRef<number | null>(null);

  useEffect(() => {
    return () => {
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current);
      }
    };
  }, []);

  useEffect(() => {
    if (!uri) {
      setSvgMarkup('');
      return;
    }
    void QRCode.toString(uri, {
      type: 'svg',
      margin: 2,
      color: { dark: '#1C1B19', light: '#FFFFFF' },
    })
      .then(setSvgMarkup)
      .catch(() => setSvgMarkup(''));
  }, [uri]);

  const handleCopy = async () => {
    if (!uri) return;
    try {
      await navigator.clipboard.writeText(uri);
      setCopied(true);
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current);
      }
      copyTimerRef.current = window.setTimeout(() => setCopied(false), 1800);
    } catch {
      // ignore
    }
  };

  const handleRotate = async () => {
    setRotating(true);
    try {
      await rotateLocalToken();
    } finally {
      setRotating(false);
    }
  };

  return (
    <ModalShell
      title="手机配对 QR"
      subtitle="使用同一 Wi-Fi LAN 或 Tailscale 网络下的 Tern Android 端扫码连接（直连，不走代理）"
      onClose={() => setActiveModal(null)}
      maxWidth="max-w-md"
    >
      <div className="flex flex-col items-center space-y-4 text-center">
        {candidateUrls.length > 1 && (
          <div className="w-full space-y-1.5 text-left">
            <div className="flex items-center justify-between text-[11px] text-[var(--ink-faint)]">
              <span>选择直连网络地址</span>
              <span className="rounded-full bg-[var(--ok)]/10 px-1.5 py-0.5 text-[10px] font-medium text-[var(--ok)]">
                直连 · NO_PROXY
              </span>
            </div>
            <div className="flex flex-wrap gap-1.5">
              {candidateUrls.map((cand) => {
                const kind = classifyEndpointKind(cand);
                const hostLabel = cand.replace(/^https?:\/\//i, '');
                const isSelected = cand === activeEndpoint;
                return (
                  <button
                    key={cand}
                    type="button"
                    onClick={() => setSelectedUrl(cand)}
                    className={`flex items-center gap-1.5 rounded-lg border px-2.5 py-1.5 text-[11.5px] transition ${
                      isSelected
                        ? 'border-[var(--accent)] bg-[var(--accent-soft)] font-medium text-[var(--accent-ink)]'
                        : 'border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] text-[var(--ink-secondary)] hover:border-[var(--border-strong)]'
                    }`}
                  >
                    <span className="rounded bg-[var(--bg-surface)] px-1 py-0.5 text-[10px] font-semibold">
                      {kind}
                    </span>
                    <span className="font-mono text-[11px]">{hostLabel}</span>
                  </button>
                );
              })}
            </div>
          </div>
        )}

        <div className="flex h-56 w-56 items-center justify-center rounded-2xl border border-[var(--border-subtle)] bg-white p-3 shadow-[var(--shadow-card)]">
          {svgMarkup ? (
            <div
              className="h-full w-full [&>svg]:h-full [&>svg]:w-full"
              dangerouslySetInnerHTML={{ __html: svgMarkup }}
            />
          ) : (
            <QrCode className="h-12 w-12 text-[var(--ink-faint)]" />
          )}
        </div>

        <div className="w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3 text-left text-[11.5px]">
          <div className="flex items-center justify-between gap-2">
            <span className="text-[11px] text-[var(--ink-faint)]">
              连接地址（{classifyEndpointKind(activeEndpoint)}）
            </span>
            <span className="shrink-0 text-[10px] font-medium text-[var(--ok)]">
              直连 · NO_PROXY
            </span>
          </div>
          <div className="mt-0.5 break-all font-mono text-[12px] text-[var(--ink-primary)]">
            {activeEndpoint || '暂不可用'}
          </div>
          <div className="mt-2 text-[11px] text-[var(--ink-faint)]">配对 URI</div>
          <div className="mt-0.5 break-all font-mono text-[11px] text-[var(--ink-muted)]">
            {uri || 'Bridge 暂不可用'}
          </div>
        </div>

        <div className="flex w-full items-center justify-between gap-2">
          <button
            type="button"
            disabled={!uri}
            onClick={() => void handleCopy()}
            className="flex flex-1 items-center justify-center gap-1.5 rounded-lg bg-[var(--ink-primary)] py-2 text-[12px] font-medium text-[var(--bg-surface)] hover:opacity-90 disabled:opacity-40"
          >
            {copied ? <Check className="h-3.5 w-3.5" /> : <Copy className="h-3.5 w-3.5" />}
            {copied ? '已复制 URI' : '复制配对 URI'}
          </button>
          <button
            type="button"
            disabled={rotating}
            onClick={() => void handleRotate()}
            className="inline-flex shrink-0 items-center gap-1.5 rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] px-3 py-2 text-[12px] font-medium text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)] disabled:opacity-50"
          >
            <RotateCw className={`h-3.5 w-3.5 ${rotating ? 'animate-spin' : ''}`} />
            轮换令牌
          </button>
        </div>
      </div>
    </ModalShell>
  );
}

export function NewSessionModal() {
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const draftProjectId = useAppStore((s) => s.draftProjectId);
  const draftWorktreePath = useAppStore((s) => s.draftWorktreePath);
  const selectedProjectFilter = useAppStore((s) => s.selectedProjectFilter);
  const worktreesUnsupported = useAppStore(
    (s) => Boolean(s.unsupportedCapabilitiesByServer[s.activeServerId]?.worktrees)
  );
  const addProjectPath = useAppStore((s) => s.addProjectPath);
  const loadWorktrees = useAppStore((s) => s.loadWorktrees);
  const createSession = useAppStore((s) => s.createSession);
  const scheduleDraftPrewarm = useAppStore((s) => s.scheduleDraftPrewarm);
  const cancelDraftPrewarm = useAppStore((s) => s.cancelDraftPrewarm);
  const setActiveModal = useAppStore((s) => s.setActiveModal);

  const activeServer = servers.find((s) => s.id === activeServerId);

  const [projectId, setProjectId] = useState(
    normalizeProjectTarget(draftProjectId) || normalizeProjectTarget(selectedProjectFilter)
  );
  const [worktreePath, setWorktreePath] = useState(draftWorktreePath ?? '');
  const [loadingWorktrees, setLoadingWorktrees] = useState(false);
  const [showAddProject, setShowAddProject] = useState(false);
  const [newProjectPath, setNewProjectPath] = useState('');
  const [newProjectName, setNewProjectName] = useState('');
  const [addingProject, setAddingProject] = useState(false);
  const [projectError, setProjectError] = useState<string | null>(null);
  const [title, setTitle] = useState('');
  const [sandbox, setSandbox] = useState(false);
  const [additionalDirs, setAdditionalDirs] = useState<string[]>([]);
  const [dirInput, setDirInput] = useState('');
  const [error, setError] = useState<string | null>(null);

  const ime = useImeComposition();
  const pk = projectId ? projectKey(activeServerId, projectId) : '';
  const worktrees = useAppStore((s) => (pk ? s.worktreesByProject[pk] : undefined)) ?? EMPTY_WORKTREES;
  const managedWorktrees = worktrees.filter((w) => !w.is_main && w.managed);

  useEffect(() => {
    scheduleDraftPrewarm(activeServerId, { projectId, sandbox });
    return () => {
      cancelDraftPrewarm(activeServerId);
    };
  }, [scheduleDraftPrewarm, cancelDraftPrewarm, activeServerId, projectId, sandbox]);

  const handleLoadWorktrees = async () => {
    if (!projectId || loadingWorktrees || worktreesUnsupported) return;
    setLoadingWorktrees(true);
    try {
      await loadWorktrees(projectId).catch(() => []);
    } finally {
      setLoadingWorktrees(false);
    }
  };

  const handlePickNewProjectDir = async () => {
    const picked = await tauri.pickFolderDialog('选择项目目录');
    if (picked) {
      setNewProjectPath(picked);
      setProjectError(null);
    }
  };

  const handleAddProject = async () => {
    const cleanPath = newProjectPath.trim();
    if (!cleanPath) {
      setProjectError('请输入项目绝对路径。');
      return;
    }
    if (isForbiddenGeminiPath(cleanPath)) {
      setProjectError('已拦截：不允许添加 .gemini 目录。');
      return;
    }
    setAddingProject(true);
    setProjectError(null);
    const beforeIds = new Set(
      (useAppStore.getState().projectsByServer[activeServerId] ?? []).map((p) => p.id)
    );
    try {
      await addProjectPath(cleanPath, newProjectName.trim() || undefined);
      const after = useAppStore.getState().projectsByServer[activeServerId] ?? [];
      const matched =
        after.find((p) => !beforeIds.has(p.id)) ??
        after.find((p) => p.path === cleanPath);
      if (matched) {
        setProjectId(matched.id);
        setWorktreePath('');
        setNewProjectPath('');
        setNewProjectName('');
        setShowAddProject(false);
      }
    } finally {
      setAddingProject(false);
    }
  };

  const addDir = (raw: string) => {
    const clean = raw.trim();
    if (!clean) return;
    if (isForbiddenGeminiPath(clean)) {
      setError('已拦截：不允许添加 .gemini 目录。');
      return;
    }
    setError(null);
    if (!additionalDirs.includes(clean)) {
      setAdditionalDirs((prev) => [...prev, clean]);
    }
    setDirInput('');
  };

  const handlePickExtraDir = async () => {
    const picked = await tauri.pickFolderDialog('添加附加目录');
    if (picked) addDir(picked);
  };

  const handleCreate = async () => {
    await createSession({
      projectId,
      sandbox,
      title: title.trim() || undefined,
      additionalDirs,
      worktreePath: projectId ? worktreePath : '',
    });
  };

  return (
    <ModalShell
      title="新建对话"
      subtitle="配置主工作区、可选 Git Worktree 或 Sandbox 隔离与多目录范围"
      onClose={() => setActiveModal(null)}
      maxWidth="max-w-lg"
    >
      <div className="space-y-4">
        <div className="space-y-1.5">
          <div className="flex items-center justify-between gap-2">
            <label
              htmlFor="new-session-primary-workspace"
              className="text-[12px] font-medium text-[var(--ink-secondary)]"
            >
              主工作区
            </label>
            <button
              type="button"
              onClick={() => {
                setShowAddProject((prev) => !prev);
                setProjectError(null);
              }}
              className="inline-flex items-center gap-1 rounded-md px-2 py-0.5 text-[11.5px] font-medium text-[var(--accent-ink)] transition hover:bg-[var(--accent-soft)]"
            >
              <FolderPlus className="h-3.5 w-3.5" />
              <span>+ 添加项目</span>
            </button>
          </div>
          <select
            id="new-session-primary-workspace"
            value={projectId}
            onChange={(e) => {
              setProjectId(e.target.value);
              setWorktreePath('');
            }}
            className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-2 text-[12.5px] text-[var(--ink-primary)] focus:outline-none"
          >
            <option value="">无项目（通用 / 不关联项目）</option>
            {projects.map((p) => (
              <option key={p.id} value={p.id}>
                {p.name} ({p.path})
              </option>
            ))}
          </select>

          {showAddProject && (
            <div className="space-y-2 rounded-xl border border-[var(--border-card)] bg-[var(--bg-surface-subtle)] p-3">
              <div className="flex items-center justify-between gap-2">
                <span className="text-[11.5px] font-medium text-[var(--ink-primary)]">
                  {activeServer?.isLocal ? '添加本地项目目录' : '添加远端项目路径'}
                </span>
                {activeServer?.isLocal && (
                  <button
                    type="button"
                    onClick={() => void handlePickNewProjectDir()}
                    className="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[11px] font-medium text-[var(--accent-ink)] hover:bg-[var(--accent-soft)]"
                  >
                    <FolderPlus className="h-3 w-3" />
                    浏览…
                  </button>
                )}
              </div>
              <input
                value={newProjectPath}
                onChange={(e) => {
                  setNewProjectPath(e.target.value);
                  setProjectError(null);
                }}
                {...ime.compositionProps}
                onKeyDown={(e) => {
                  if (ime.isComposing(e)) return;
                  if (e.key === 'Enter') {
                    e.preventDefault();
                    void handleAddProject();
                  }
                }}
                placeholder={activeServer?.isLocal ? 'C:\\Projects\\my-repo' : '/home/dev/my-repo'}
                aria-label="新项目路径"
                className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[11.5px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
              />
              <div className="flex items-center gap-1.5">
                <input
                  value={newProjectName}
                  onChange={(e) => setNewProjectName(e.target.value)}
                  {...ime.compositionProps}
                  onKeyDown={(e) => {
                    if (ime.isComposing(e)) return;
                    if (e.key === 'Enter') {
                      e.preventDefault();
                      void handleAddProject();
                    }
                  }}
                  placeholder="显示名称（可选）"
                  aria-label="新项目名称"
                  className="min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 text-[11.5px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
                />
                <button
                  type="button"
                  disabled={addingProject || !newProjectPath.trim()}
                  onClick={() => void handleAddProject()}
                  className="inline-flex items-center gap-1 rounded-lg bg-[var(--ink-primary)] px-3 py-1.5 text-[11.5px] font-medium text-[var(--bg-surface)] hover:opacity-90 disabled:opacity-45"
                >
                  {addingProject && <Loader2 className="h-3 w-3 animate-spin" />}
                  <span>添加</span>
                </button>
              </div>
              {projectError && <div className="text-[11px] text-[var(--danger)]">{projectError}</div>}
            </div>
          )}

          {projectId && !worktreesUnsupported && (
            <div className="space-y-1 pt-0.5">
              <div className="flex items-center justify-between gap-2">
                <label
                  htmlFor="new-session-worktree"
                  className="inline-flex items-center gap-1 text-[11.5px] font-medium text-[var(--ink-muted)]"
                >
                  <GitFork className="h-3 w-3" />
                  <span>Git Worktree（可选）</span>
                </label>
                <button
                  type="button"
                  disabled={loadingWorktrees}
                  onClick={() => void handleLoadWorktrees()}
                  className="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[11px] font-medium text-[var(--accent-ink)] hover:bg-[var(--accent-soft)] disabled:opacity-50"
                >
                  {loadingWorktrees && <Loader2 className="h-3 w-3 animate-spin" />}
                  <span>{worktrees.length > 0 ? '刷新列表' : '加载 Worktree'}</span>
                </button>
              </div>
              {(managedWorktrees.length > 0 || worktreePath) && (
                <select
                  id="new-session-worktree"
                  value={worktreePath}
                  onChange={(e) => setWorktreePath(e.target.value)}
                  className="w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 font-mono text-[11.5px] text-[var(--ink-primary)] focus:outline-none"
                >
                  <option value="">主工作区</option>
                  {worktreePath && !managedWorktrees.some((w) => w.path === worktreePath) && (
                    <option value={worktreePath}>{worktreePath}</option>
                  )}
                  {managedWorktrees.map((w) => (
                    <option key={w.path} value={w.path}>
                      {w.slug} ({w.branch || w.head.slice(0, 7)})
                    </option>
                  ))}
                </select>
              )}
            </div>
          )}
        </div>

        <label className="block text-[12px] font-medium text-[var(--ink-secondary)]">
          对话标题（可选）
          <input
            value={title}
            onChange={(e) => setTitle(e.target.value)}
            {...ime.compositionProps}
            placeholder="例如：重构鉴权中间件"
            className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[12.5px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
          />
        </label>

        <div className="flex items-center justify-between gap-3 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3.5 py-2.5">
          <div className="flex min-w-0 items-center gap-2.5">
            <Shield className="h-4 w-4 shrink-0 text-[var(--ok)]" />
            <div className="min-w-0">
              <div className="text-[12.5px] font-medium text-[var(--ink-primary)]">
                Sandbox 模式（<code className="font-mono text-[11px]">--sandbox</code>）
              </div>
              <div className="text-[11px] text-[var(--ink-muted)]">
                在隔离的官方 agy Sandbox 进程池中运行
              </div>
            </div>
          </div>
          <ToggleSwitch checked={sandbox} label="Sandbox 模式" onChange={setSandbox} />
        </div>

        {/* Multi-directory additional_dirs */}
        <div className="space-y-2">
          <div className="flex items-center justify-between gap-2">
            <span className="text-[12px] font-medium text-[var(--ink-secondary)]">
              附加目录（<code className="font-mono text-[11px]">additional_dirs</code>）
            </span>
            {activeServer?.isLocal && (
              <button
                type="button"
                onClick={() => void handlePickExtraDir()}
                className="inline-flex items-center gap-1 rounded-md px-2 py-0.5 text-[11.5px] font-medium text-[var(--accent-ink)] hover:bg-[var(--accent-soft)]"
              >
                <FolderPlus className="h-3.5 w-3.5" />
                浏览…
              </button>
            )}
          </div>
          <div className="flex gap-1.5">
            <input
              value={dirInput}
              onChange={(e) => setDirInput(e.target.value)}
              {...ime.compositionProps}
              onKeyDown={(e) => {
                if (ime.isComposing(e)) return;
                if (e.key === 'Enter') {
                  e.preventDefault();
                  addDir(dirInput);
                }
              }}
              placeholder="输入其他仓库绝对路径…"
              aria-label="附加目录路径"
              className="min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1.5 font-mono text-[11.5px] text-[var(--ink-primary)] focus:outline-none"
            />
            <button
              type="button"
              onClick={() => addDir(dirInput)}
              aria-label="添加附加目录"
              className="rounded-lg border border-[var(--border-strong)] px-2.5 py-1.5 text-[12px] hover:bg-[var(--bg-surface-hover)]"
            >
              <Plus className="h-3.5 w-3.5" />
            </button>
          </div>
          {additionalDirs.length > 0 && (
            <div className="flex flex-wrap gap-1.5">
              {additionalDirs.map((d) => (
                <span
                  key={d}
                  className="inline-flex max-w-full items-center gap-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2 py-0.5 font-mono text-[11px] text-[var(--ink-secondary)]"
                >
                  <span className="truncate">{d}</span>
                  <button
                    type="button"
                    aria-label={`移除目录 ${d}`}
                    onClick={() => setAdditionalDirs((prev) => prev.filter((x) => x !== d))}
                    className="shrink-0 text-[var(--ink-faint)] hover:text-[var(--danger)]"
                  >
                    <X className="h-3 w-3" />
                  </button>
                </span>
              ))}
            </div>
          )}
          {error && <div className="text-[11.5px] text-[var(--danger)]">{error}</div>}
        </div>

        <div className="flex justify-end gap-2 pt-1">
          <button
            type="button"
            onClick={() => setActiveModal(null)}
            className="rounded-lg px-3 py-1.5 text-[12.5px] text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)]"
          >
            取消
          </button>
          <button
            type="button"
            onClick={() => void handleCreate()}
            className="rounded-lg bg-[var(--ink-primary)] px-4 py-1.5 text-[12.5px] font-medium text-[var(--bg-surface)] hover:opacity-90"
          >
            创建对话
          </button>
        </div>
      </div>
    </ModalShell>
  );
}
