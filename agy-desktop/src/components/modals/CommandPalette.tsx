import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import {
  AtSign,
  Blocks,
  ClipboardCopy,
  FileCode2,
  FileDiff,
  FolderOpen,
  FolderPlus,
  Gauge,
  GitFork,
  Hash,
  Keyboard,
  Laptop,
  Loader2,
  MessageSquare,
  MessageSquareText,
  Minimize2,
  Monitor,
  Moon,
  PanelLeft,
  PanelRight,
  Plus,
  QrCode,
  RefreshCw,
  Search,
  Server,
  Settings,
  Shield,
  ShieldAlert,
  SlidersHorizontal,
  Sparkles,
  Square,
  Sun,
  TerminalSquare,
  Users,
} from 'lucide-react';
import { fuzzyMatch } from '../../lib/fuzzy';
import { useImeComposition } from '../../lib/ime';
import {
  formatChordTokens,
  isMacPlatform,
  SHORTCUT_BY_ID,
  type ShortcutId,
} from '../../lib/keybindings';
import { expandPromptSnippet, loadPromptSnippets } from '../../lib/promptSnippets';
import {
  deriveSessionWorktreePath,
  formatWorktreeSlug,
  resolveEffectiveWorktreePath,
} from '../../lib/worktreePath';
import { collectChildSessionIds } from '../../state/childSessions';
import {
  gitBranchCacheKey,
  PROJECT_FILTER_ALL,
  PROJECT_FILTER_NONE,
  sessionKey,
  useAppStore,
} from '../../state/useAppStore';
import type { SessionSearchHit } from '../../types/models';
import { exportSessionAsMarkdown } from '../../utils/format';

export type PaletteMode = 'all' | 'commands' | 'files' | 'sessions';

export interface CommandPaletteProps {
  initialMode?: PaletteMode;
  onOpenShortcuts?: () => void;
  onFocusComposer?: () => void;
  onFocusSidebarFilter?: () => void;
}

type ItemBucket = 'commands' | 'files' | 'sessions';

interface PaletteItem {
  id: string;
  bucket: ItemBucket;
  group: string;
  label: string;
  detail?: string;
  keywords?: string;
  titleTooltip?: string;
  archived?: boolean;
  shortcutId?: ShortcutId;
  badgeTone?: 'warn' | 'accent';
  icon: typeof Search;
  run: () => void;
  secondaryAction?: {
    title: string;
    label: string;
    run: () => void;
  };
}

interface RankedPaletteItem {
  item: PaletteItem;
  labelMatches: number[];
  detailMatches: number[];
  score: number;
}

const MAX_PALETTE_RESULTS = 150;
const TRANSCRIPT_SEARCH_DEBOUNCE_MS = 200;
const MODE_ORDER: readonly PaletteMode[] = ['all', 'commands', 'files', 'sessions'];

const MODE_CHIPS: readonly { id: PaletteMode; label: string; prefix?: string }[] = [
  { id: 'all', label: 'All' },
  { id: 'commands', label: 'Commands', prefix: '>' },
  { id: 'files', label: 'Files', prefix: '@' },
  { id: 'sessions', label: 'Sessions', prefix: '#' },
];

function HighlightedText({ text, matches }: { text: string; matches: readonly number[] }) {
  if (!matches.length) return <>{text}</>;
  const matchSet = new Set(matches);
  const segments: ReactNode[] = [];
  let i = 0;
  while (i < text.length) {
    const isHit = matchSet.has(i);
    let j = i + 1;
    while (j < text.length && matchSet.has(j) === isHit) j += 1;
    const slice = text.slice(i, j);
    if (isHit) {
      segments.push(
        <mark
          key={i}
          className="rounded-[2px] bg-[var(--accent-soft)] px-[1px] font-semibold text-[var(--accent-ink)]"
        >
          {slice}
        </mark>
      );
    } else {
      segments.push(<span key={i}>{slice}</span>);
    }
    i = j;
  }
  return <>{segments}</>;
}

function findSubstringMatchIndices(text: string, query: string): number[] {
  const q = query.trim().toLowerCase();
  if (!q || !text) return [];
  const lower = text.toLowerCase();
  const idx = lower.indexOf(q);
  if (idx === -1) return [];
  const out: number[] = [];
  for (let i = 0; i < q.length; i += 1) {
    out.push(idx + i);
  }
  return out;
}

function splitFilePath(relPath: string): { name: string; dir: string } {
  const norm = relPath.replace(/\\/g, '/');
  const slash = norm.lastIndexOf('/');
  if (slash < 0) return { name: norm, dir: '' };
  return { name: norm.slice(slash + 1), dir: norm.slice(0, slash) };
}

function parseModeAndQuery(rawQuery: string, baseMode: PaletteMode): {
  effectiveMode: PaletteMode;
  searchQuery: string;
  hasPrefix: boolean;
} {
  const leading = rawQuery.trimStart();
  if (leading.startsWith('>')) {
    return { effectiveMode: 'commands', searchQuery: leading.slice(1).trim(), hasPrefix: true };
  }
  if (leading.startsWith('@')) {
    return { effectiveMode: 'files', searchQuery: leading.slice(1).trim(), hasPrefix: true };
  }
  if (leading.startsWith('#')) {
    return { effectiveMode: 'sessions', searchQuery: leading.slice(1).trim(), hasPrefix: true };
  }
  return { effectiveMode: baseMode, searchQuery: rawQuery.trim(), hasPrefix: false };
}

export function CommandPalette({
  initialMode = 'all',
  onOpenShortcuts,
  onFocusComposer,
  onFocusSidebarFilter,
}: CommandPaletteProps = {}) {
  const servers = useAppStore((s) => s.servers);
  const projectsByServer = useAppStore((s) => s.projectsByServer);
  const sessionsByServer = useAppStore((s) => s.sessionsByServer);
  const activityBySession = useAppStore((s) => s.activityBySession);
  const childSessionRegistry = useAppStore((s) => s.childSessionRegistry);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const draftProjectId = useAppStore((s) => s.draftProjectId);
  const draftWorktreePath = useAppStore((s) => s.draftWorktreePath);
  const selectedProjectFilter = useAppStore((s) => s.selectedProjectFilter);
  const gitBranchesByProject = useAppStore((s) => s.gitBranchesByProject);
  const pendingPermissions = useAppStore((s) => s.pendingPermissions);
  const sidebarCollapsed = useAppStore((s) => s.sidebarCollapsed);
  const rightPaneOpen = useAppStore((s) => s.rightPaneOpen);
  const terminalOpen = useAppStore((s) => s.terminalOpen);
  const draftSandbox = useAppStore((s) => s.draftSandbox);
  const workspaceFileIndex = useAppStore((s) => s.workspaceFileIndex);
  const activeServerSearchReady = useAppStore((s) => {
    const srv = s.servers.find((item) => item.id === s.activeServerId);
    return Boolean(
      s.activeServerId &&
        !s.unsupportedCapabilitiesByServer[s.activeServerId]?.sessionSearch &&
        (s.demoMode || !srv || srv.connectionState === 'connected')
    );
  });

  const setActiveModal = useAppStore((s) => s.setActiveModal);
  const selectServer = useAppStore((s) => s.selectServer);
  const setProjectFilter = useAppStore((s) => s.setProjectFilter);
  const selectSession = useAppStore((s) => s.selectSession);
  const startNewDraft = useAppStore((s) => s.startNewDraft);
  const setDraftSandbox = useAppStore((s) => s.setDraftSandbox);
  const openLocalFolder = useAppStore((s) => s.openLocalFolder);
  const openProjectFile = useAppStore((s) => s.openProjectFile);
  const ensureWorkspaceFileIndex = useAppStore((s) => s.ensureWorkspaceFileIndex);
  const setTheme = useAppStore((s) => s.setTheme);
  const setSidebarCollapsed = useAppStore((s) => s.setSidebarCollapsed);
  const setRightPaneOpen = useAppStore((s) => s.setRightPaneOpen);
  const setRightPaneTab = useAppStore((s) => s.setRightPaneTab);
  const setRightPaneFilesSubTab = useAppStore((s) => s.setRightPaneFilesSubTab);
  const refreshRightPane = useAppStore((s) => s.refreshRightPane);
  const setTerminalOpen = useAppStore((s) => s.setTerminalOpen);
  const cancelActiveTurn = useAppStore((s) => s.cancelActiveTurn);
  const forkSession = useAppStore((s) => s.forkSession);
  const sendPrompt = useAppStore((s) => s.sendPrompt);
  const insertComposerReference = useAppStore((s) => s.insertComposerReference);
  const focusComposer = useAppStore((s) => s.focusComposer);
  const pushToast = useAppStore((s) => s.pushToast);

  const [mode, setMode] = useState<PaletteMode>(initialMode);
  const [query, setQuery] = useState('');
  const [selectedIndex, setSelectedIndex] = useState(0);
  const [remoteHits, setRemoteHits] = useState<SessionSearchHit[]>([]);
  const [remoteSearching, setRemoteSearching] = useState(false);
  const snippets = useMemo(() => loadPromptSnippets(), []);
  const remoteSearchAttemptRef = useRef(0);

  const inputRef = useRef<HTMLInputElement>(null);
  const itemRefs = useRef(new Map<number, HTMLButtonElement>());
  const navOriginRef = useRef<'keyboard' | 'pointer'>('keyboard');
  const paletteIme = useImeComposition();
  const isMac = useMemo(() => isMacPlatform(), []);

  useEffect(() => {
    setMode(initialMode);
  }, [initialMode]);

  const { effectiveMode, searchQuery } = useMemo(
    () => parseModeAndQuery(query, mode),
    [query, mode]
  );

  // Ensure workspace files are indexed whenever palette opens in All or Files mode
  useEffect(() => {
    if (effectiveMode === 'files' || effectiveMode === 'all') {
      void ensureWorkspaceFileIndex();
    }
  }, [effectiveMode, ensureWorkspaceFileIndex]);

  // Debounced cross-session transcript search (200ms, AbortController, hold-prior-rows)
  useEffect(() => {
    const scopeEligible = effectiveMode === 'all' || effectiveMode === 'sessions';

    if (!scopeEligible || !activeServerSearchReady || searchQuery.length < 2) {
      remoteSearchAttemptRef.current += 1;
      setRemoteHits([]);
      setRemoteSearching(false);
      return;
    }

    const attempt = remoteSearchAttemptRef.current + 1;
    remoteSearchAttemptRef.current = attempt;
    const controller = new AbortController();
    setRemoteSearching(true);

    const timer = setTimeout(() => {
      void useAppStore
        .getState()
        .searchSessions(activeServerId, searchQuery, {
          limit: 20,
          includeArchived: false,
          signal: controller.signal,
        })
        .then((res) => {
          if (controller.signal.aborted || remoteSearchAttemptRef.current !== attempt) return;
          if (res.unsupported) {
            setRemoteHits([]);
          } else {
            setRemoteHits(res.results ?? []);
          }
          setRemoteSearching(false);
        })
        .catch(() => {
          if (controller.signal.aborted || remoteSearchAttemptRef.current !== attempt) return;
          setRemoteSearching(false);
        });
    }, TRANSCRIPT_SEARCH_DEBOUNCE_MS);

    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [activeServerId, effectiveMode, searchQuery, activeServerSearchReady]);

  const activeSession = useMemo(() => {
    if (!activeSessionId) return null;
    const list = sessionsByServer[activeServerId] ?? [];
    return list.find((s) => s.session_id === activeSessionId) ?? null;
  }, [sessionsByServer, activeServerId, activeSessionId]);

  const allItems = useMemo<PaletteItem[]>(() => {
    const out: PaletteItem[] = [];

    // 1. Pending permission jump (high priority when awaiting approval)
    if (pendingPermissions.length > 0) {
      const firstPerm = pendingPermissions[0];
      out.push({
        id: `perm_jump_${firstPerm.req_id}`,
        bucket: 'commands',
        group: 'Approval',
        label: `Jump to Pending Approval (${pendingPermissions.length})`,
        detail: `${firstPerm.tool_name}: ${firstPerm.command_or_path || firstPerm.title}`,
        keywords: 'permission approve 审批 授权 权限',
        badgeTone: 'warn',
        icon: ShieldAlert,
        run: () => {
          setActiveModal(null);
          void selectSession(firstPerm.server_id, firstPerm.session_id);
        },
      });
    }

    // 2. Active-session & workspace commands
    out.push(
      {
        id: 'act_new_thread',
        bucket: 'commands',
        group: 'Actions',
        label: 'New Thread',
        detail: 'Start a fresh conversation · 新建对话',
        keywords: 'new chat draft 新聊天 新建',
        shortcutId: 'session.new',
        icon: Plus,
        run: () => {
          setActiveModal(null);
          startNewDraft();
        },
      },
      {
        id: 'act_new_thread_options',
        bucket: 'commands',
        group: 'Actions',
        label: 'New Thread with Options (Sandbox / Dirs)',
        detail: 'Configure pool and additional directories · 高级新建选项',
        keywords: 'sandbox workspace directory 高级 沙箱',
        icon: SlidersHorizontal,
        run: () => setActiveModal('new-session'),
      },
      {
        id: 'act_focus_composer',
        bucket: 'commands',
        group: 'Actions',
        label: 'Focus Prompt Composer',
        detail: 'Jump cursor to the prompt input · 聚焦输入框',
        keywords: 'input prompt focus 输入框',
        shortcutId: 'composer.focus',
        icon: MessageSquare,
        run: () => {
          setActiveModal(null);
          requestAnimationFrame(() => {
            if (onFocusComposer) {
              onFocusComposer();
            } else {
              const el = document.querySelector<HTMLTextAreaElement>(
                'textarea[data-testid="composer-prompt-input"]'
              );
              el?.focus();
            }
          });
        },
      },
      {
        id: 'act_focus_sidebar_filter',
        bucket: 'commands',
        group: 'Actions',
        label: 'Filter Sidebar Threads',
        detail: 'Focus the thread filter search box · 筛选侧边栏对话',
        keywords: 'search filter sidebar threads 筛选 搜索',
        shortcutId: 'sidebar.filter',
        icon: Search,
        run: () => {
          setActiveModal(null);
          requestAnimationFrame(() => {
            onFocusSidebarFilter?.();
          });
        },
      },
      {
        id: 'act_open_folder',
        bucket: 'commands',
        group: 'Actions',
        label: 'Open Local Folder',
        detail: 'Add a workspace directory on This PC · 打开本地文件夹',
        keywords: 'project directory workspace 项目 文件夹',
        icon: FolderPlus,
        run: () => {
          setActiveModal(null);
          void openLocalFolder();
        },
      }
    );

    if (activeSession) {
      if (activeSession.status === 'running') {
        out.push({
          id: 'act_cancel_turn',
          bucket: 'commands',
          group: 'Session',
          label: 'Stop Active Turn',
          detail: 'Cancel the currently streaming response · 停止当前生成',
          keywords: 'cancel abort stop 停止 取消',
          badgeTone: 'warn',
          icon: Square,
          run: () => {
            setActiveModal(null);
            void cancelActiveTurn();
          },
        });
      }

      out.push(
        {
          id: 'act_fork_session',
          bucket: 'commands',
          group: 'Session',
          label: 'Fork Current Thread',
          detail: 'Create an independent branch from this conversation · 分支当前对话',
          keywords: 'branch fork clone 分支 复制',
          icon: GitFork,
          run: () => {
            setActiveModal(null);
            void forkSession();
          },
        },
        {
          id: 'act_compact_session',
          bucket: 'commands',
          group: 'Session',
          label: 'Compact Thread Context (/compact)',
          detail: 'Summarize conversation history to free context window · 压缩上下文',
          keywords: 'compact context summarize 压缩 上下文',
          icon: Minimize2,
          run: () => {
            setActiveModal(null);
            void sendPrompt('/compact');
          },
        },
        {
          id: 'act_copy_transcript',
          bucket: 'commands',
          group: 'Session',
          label: 'Copy Thread Transcript (Markdown)',
          detail: 'Copy active conversation to clipboard · 复制对话记录',
          keywords: 'copy export markdown transcript 复制 导出',
          icon: ClipboardCopy,
          run: () => {
            const key = sessionKey(activeServerId, activeSession.session_id);
            const items = useAppStore.getState().chatItemsBySession[key] ?? [];
            const md = exportSessionAsMarkdown(activeSession, items);
            setActiveModal(null);
            if (navigator.clipboard?.writeText) {
              void navigator.clipboard
                .writeText(md)
                .then(() => pushToast({ kind: 'success', title: 'Thread transcript copied' }))
                .catch((err) =>
                  pushToast({
                    kind: 'error',
                    title: 'Failed to copy transcript',
                    detail: (err as Error).message,
                  })
                );
            }
          },
        },
        {
          id: 'act_copy_session_id',
          bucket: 'commands',
          group: 'Session',
          label: 'Copy Active Session ID',
          detail: activeSession.session_id,
          keywords: 'copy session id uuid 复制 会话',
          icon: Hash,
          run: () => {
            const sid = activeSession.session_id;
            setActiveModal(null);
            if (navigator.clipboard?.writeText) {
              void navigator.clipboard
                .writeText(sid)
                .then(() => pushToast({ kind: 'success', title: 'Session ID copied', detail: sid }))
                .catch(() => {});
            }
          },
        }
      );
    } else {
      out.push({
        id: 'act_toggle_draft_sandbox',
        bucket: 'commands',
        group: 'Draft',
        label: draftSandbox ? 'Disable Draft Sandbox (--sandbox)' : 'Enable Draft Sandbox (--sandbox)',
        detail: 'Toggle isolated sandbox pool for the next new thread · 切换沙箱模式',
        keywords: 'sandbox pool isolation 沙箱',
        badgeTone: draftSandbox ? 'accent' : undefined,
        icon: Shield,
        run: () => {
          setDraftSandbox(!draftSandbox);
          setActiveModal(null);
        },
      });
    }

    // 3. View & Inspector actions
    out.push(
      {
        id: 'act_toggle_sidebar',
        bucket: 'commands',
        group: 'View',
        label: sidebarCollapsed ? 'Expand Sidebar' : 'Collapse Sidebar',
        detail: 'Toggle the threads & projects sidebar · 切换侧边栏',
        keywords: 'sidebar panel nav 侧边栏',
        shortcutId: 'sidebar.toggle',
        icon: PanelLeft,
        run: () => {
          setSidebarCollapsed(!sidebarCollapsed);
          setActiveModal(null);
        },
      },
      {
        id: 'act_toggle_terminal',
        bucket: 'commands',
        group: 'View',
        label: terminalOpen ? 'Hide Interactive Terminal' : 'Open Interactive Terminal',
        detail: 'ConPTY shells stay alive while hidden · 切换终端',
        keywords: 'terminal shell powershell cmd conpty 终端',
        shortcutId: 'terminal.toggle',
        icon: TerminalSquare,
        run: () => {
          setTerminalOpen(!terminalOpen);
          setActiveModal(null);
        },
      },
      {
        id: 'act_toggle_inspector',
        bucket: 'commands',
        group: 'View',
        label: rightPaneOpen ? 'Hide Right Inspector Pane' : 'Open Right Inspector Pane',
        detail: 'Diff · Files & Git · Swarm · 切换右侧检查器',
        keywords: 'inspector right pane 检查器',
        shortcutId: 'inspector.toggle',
        icon: PanelRight,
        run: () => {
          setRightPaneOpen(!rightPaneOpen);
          setActiveModal(null);
        },
      },
      {
        id: 'act_inspector_diff',
        bucket: 'commands',
        group: 'Inspector',
        label: 'Open Diff Inspector',
        detail: 'Review staged & unstaged workspace changes · 查看 Diff',
        keywords: 'git diff changes 变更 差异',
        shortcutId: 'inspector.diff',
        icon: FileDiff,
        run: () => {
          setRightPaneTab('diff');
          setActiveModal(null);
        },
      },
      {
        id: 'act_inspector_files',
        bucket: 'commands',
        group: 'Inspector',
        label: 'Open Files & Git Inspector',
        detail: 'Browse workspace files, git status, and commit log · 文件与 Git',
        keywords: 'files tree git log status 文件 历史',
        shortcutId: 'inspector.files',
        icon: FolderOpen,
        run: () => {
          setRightPaneFilesSubTab('files', { openPane: true });
          setActiveModal(null);
        },
      },
      {
        id: 'act_inspector_git',
        bucket: 'commands',
        group: 'Inspector',
        label: 'Open Git Status & History',
        detail: 'Inspect staged changes, commits, and quick git actions · Git 状态与提交',
        keywords: 'git status commit log stage branches 历史 提交',
        shortcutId: 'inspector.git',
        icon: FolderOpen,
        run: () => {
          setRightPaneFilesSubTab('git', { openPane: true });
          setActiveModal(null);
        },
      },
      {
        id: 'act_inspector_swarm',
        bucket: 'commands',
        group: 'Inspector',
        label: 'Open Swarm & Subagents Inspector',
        detail: 'Inspect active subagents and swarm message board · Swarm 面板',
        keywords: 'swarm subagent workers board 协作',
        shortcutId: 'inspector.swarm',
        icon: Users,
        run: () => {
          setRightPaneTab('swarm');
          setActiveModal(null);
        },
      },
      {
        id: 'act_refresh_inspector',
        bucket: 'commands',
        group: 'Inspector',
        label: 'Refresh Right Inspector',
        detail: 'Reload Git diff, status, and workspace file tree · 刷新检查器',
        keywords: 'refresh reload git 刷新',
        icon: RefreshCw,
        run: () => {
          setActiveModal(null);
          void refreshRightPane();
        },
      }
    );

    // 4. Appearance
    out.push(
      {
        id: 'act_theme_light',
        bucket: 'commands',
        group: 'Appearance',
        label: 'Switch to Soft Light Theme',
        detail: '浅色主题',
        keywords: 'theme light 浅色',
        icon: Sun,
        run: () => {
          void setTheme('light');
          setActiveModal(null);
        },
      },
      {
        id: 'act_theme_dark',
        bucket: 'commands',
        group: 'Appearance',
        label: 'Switch to Warm Dark Theme',
        detail: '深色主题',
        keywords: 'theme dark 深色',
        icon: Moon,
        run: () => {
          void setTheme('dark');
          setActiveModal(null);
        },
      },
      {
        id: 'act_theme_system',
        bucket: 'commands',
        group: 'Appearance',
        label: 'Follow System Theme',
        detail: '跟随系统外观',
        keywords: 'theme system auto 系统',
        icon: Laptop,
        run: () => {
          void setTheme('system');
          setActiveModal(null);
        },
      }
    );

    // 5. Panels & Modals
    out.push(
      {
        id: 'act_shortcuts',
        bucket: 'commands',
        group: 'Panels',
        label: 'Open Keyboard Shortcuts Cheatsheet',
        detail: 'View all navigation, inspector, and composer shortcuts · 快捷键速查表',
        keywords: 'shortcuts keys hotkeys cheatsheet help 快捷键 帮助',
        shortcutId: 'shortcuts.open',
        icon: Keyboard,
        run: () => {
          setActiveModal(null);
          onOpenShortcuts?.();
        },
      },
      {
        id: 'act_ecosystem',
        bucket: 'commands',
        group: 'Panels',
        label: 'Open Ecosystem (MCP / Plugins / Agents)',
        detail: 'MCP 与扩展插件管理',
        keywords: 'mcp plugins agents extensions 扩展 插件',
        icon: Blocks,
        run: () => setActiveModal('ecosystem'),
      },
      {
        id: 'act_quota',
        bucket: 'commands',
        group: 'Panels',
        label: 'Open Quota & AI Credits',
        detail: '配额与用量',
        keywords: 'usage credits quota 配额 用量',
        icon: Gauge,
        run: () => setActiveModal('quota'),
      },
      {
        id: 'act_pairing_qr',
        bucket: 'commands',
        group: 'Panels',
        label: 'Show Mobile Pairing QR Code',
        detail: '手机配对二维码',
        keywords: 'qr mobile android pair 二维码 配对',
        icon: QrCode,
        run: () => setActiveModal('pairing-qr'),
      },
      {
        id: 'act_settings',
        bucket: 'commands',
        group: 'Panels',
        label: 'Open Settings & Proxy Configuration',
        detail: '设置与代理配置',
        keywords: 'settings proxy preferences 设置 代理',
        shortcutId: 'settings.open',
        icon: Settings,
        run: () => setActiveModal('settings'),
      }
    );

    // 5.5 Prompt Snippets
    const activeProjects = projectsByServer[activeServerId] ?? [];
    const activeProject =
      (activeSession?.project_id
        ? activeProjects.find((p) => p.id === activeSession.project_id)
        : undefined) ??
      (!activeSessionId && draftProjectId && draftProjectId !== PROJECT_FILTER_NONE
        ? activeProjects.find((p) => p.id === draftProjectId)
        : undefined) ??
      (selectedProjectFilter &&
      selectedProjectFilter !== PROJECT_FILTER_ALL &&
      selectedProjectFilter !== PROJECT_FILTER_NONE
        ? activeProjects.find((p) => p.id === selectedProjectFilter)
        : undefined) ??
      activeProjects[0];

    const effectiveCwd =
      resolveEffectiveWorktreePath({
        session: activeSession,
        projectRoot: activeProject?.path,
        draftWorktreePath: !activeSessionId ? draftWorktreePath : null,
      }) ??
      activeSession?.cwd ??
      activeProject?.path ??
      '';

    const activeBranchKey = activeProject
      ? gitBranchCacheKey(
          activeServerId,
          activeProject.id,
          resolveEffectiveWorktreePath({
            session: activeSession,
            projectRoot: activeProject.path,
            draftWorktreePath: !activeSessionId ? draftWorktreePath : null,
          })
        )
      : '';
    const activeBranch =
      (activeBranchKey ? gitBranchesByProject[activeBranchKey]?.current : undefined) ??
      activeProject?.git_branch ??
      '';

    for (const snip of snippets) {
      out.push({
        id: `snippet_${snip.id}`,
        bucket: 'commands',
        group: 'Snippets',
        label: `/${snip.trigger} · ${snip.title}`,
        detail: snip.body,
        keywords: `snippet prompt template 片段 ${snip.trigger} ${snip.title}`,
        badgeTone: 'accent',
        icon: Sparkles,
        run: () => {
          const expanded = expandPromptSnippet(snip.body, {
            branch: activeBranch,
            project: activeProject?.name ?? '',
            cwd: effectiveCwd,
            date: new Date(),
          });
          setActiveModal(null);
          insertComposerReference(expanded);
          if (onFocusComposer) {
            onFocusComposer();
          } else {
            focusComposer();
          }
        },
      });
    }

    // 6. Machines
    for (const srv of servers) {
      out.push({
        id: `srv_${srv.id}`,
        bucket: 'commands',
        group: 'Machines',
        label: srv.isLocal ? 'Switch to This PC (Local)' : `Switch to ${srv.name}`,
        detail: srv.remoteUrl || srv.baseUrl,
        keywords: `machine server remote ${srv.name}`,
        icon: srv.isLocal ? Monitor : Server,
        run: () => {
          setActiveModal(null);
          void selectServer(srv.id);
        },
      });
    }

    // 7. Workspaces
    for (const proj of projectsByServer[activeServerId] ?? []) {
      out.push({
        id: `proj_${proj.id}`,
        bucket: 'commands',
        group: 'Workspaces',
        label: proj.name,
        detail: proj.git_branch ? `${proj.path} · ${proj.git_branch}` : proj.path,
        keywords: `workspace project folder ${proj.git_branch || ''}`,
        icon: FolderOpen,
        run: () => {
          setProjectFilter(proj.id);
          setActiveModal(null);
        },
      });
    }

    // 8. Threads / Sessions
    for (const srv of servers) {
      const list = sessionsByServer[srv.id] ?? [];
      const srvProjects = projectsByServer[srv.id] ?? [];
      const projMap = new Map(srvProjects.map((p) => [p.id, p]));
      const childIds = collectChildSessionIds(srv.id, list, activityBySession, childSessionRegistry);
      for (const sess of list) {
        if (childIds.has(sess.session_id)) continue;
        const proj = sess.project_id ? projMap.get(sess.project_id) : undefined;
        const wtPath = deriveSessionWorktreePath(sess, proj?.path);
        const wtSlug = formatWorktreeSlug(wtPath, { stripWorktreePrefix: true });
        const detailParts = [
          srv.isLocal ? 'This PC' : srv.name,
          proj?.name || null,
          wtSlug ? `wt:${wtSlug}` : null,
          sess.archived ? 'Archived' : sess.status,
        ].filter(Boolean);
        out.push({
          id: `sess_${srv.id}_${sess.session_id}`,
          bucket: 'sessions',
          group: sess.archived ? 'Archived' : 'Threads',
          label: sess.title || `Thread ${sess.session_id.slice(0, 8)}`,
          detail: detailParts.join(' · '),
          titleTooltip: wtPath || sess.cwd || undefined,
          archived: Boolean(sess.archived),
          keywords: `${sess.session_id} ${sess.model || ''} ${sess.pool || ''} ${proj?.name || ''} ${wtSlug} ${sess.cwd || ''}`,
          icon: MessageSquare,
          run: () => {
            setActiveModal(null);
            void selectSession(srv.id, sess.session_id);
          },
        });
      }
    }

    // 9. Workspace Files (supports both current flat and merged recursive workspaceFileIndex)
    for (const filePath of workspaceFileIndex) {
      const { name, dir } = splitFilePath(filePath);
      out.push({
        id: `file_${filePath}`,
        bucket: 'files',
        group: 'Files',
        label: name,
        detail: dir || filePath,
        keywords: filePath,
        icon: FileCode2,
        run: () => {
          setActiveModal(null);
          void openProjectFile(filePath, { focusPreview: true });
        },
        secondaryAction: {
          title: 'Insert @file mention into composer (Shift+Enter)',
          label: '@mention',
          run: () => {
            setActiveModal(null);
            const mention = /\s/.test(filePath) ? `@\`${filePath}\` ` : `@${filePath} `;
            insertComposerReference(mention);
          },
        },
      });
    }

    return out;
  }, [
    pendingPermissions,
    activeSession,
    activeSessionId,
    activeServerId,
    draftProjectId,
    draftWorktreePath,
    selectedProjectFilter,
    gitBranchesByProject,
    draftSandbox,
    sidebarCollapsed,
    terminalOpen,
    rightPaneOpen,
    servers,
    projectsByServer,
    sessionsByServer,
    activityBySession,
    childSessionRegistry,
    workspaceFileIndex,
    snippets,
    setActiveModal,
    selectSession,
    startNewDraft,
    onFocusComposer,
    onFocusSidebarFilter,
    openLocalFolder,
    cancelActiveTurn,
    forkSession,
    sendPrompt,
    pushToast,
    setDraftSandbox,
    setSidebarCollapsed,
    setTerminalOpen,
    setRightPaneOpen,
    setRightPaneTab,
    setRightPaneFilesSubTab,
    refreshRightPane,
    setTheme,
    onOpenShortcuts,
    selectServer,
    setProjectFilter,
    openProjectFile,
    insertComposerReference,
    focusComposer,
  ]);

  const bucketCounts = useMemo(() => {
    let commands = 0;
    let files = 0;
    let sessions = 0;
    for (const item of allItems) {
      if (item.archived && !searchQuery) continue;
      if (item.bucket === 'commands') commands += 1;
      else if (item.bucket === 'files') files += 1;
      else sessions += 1;
    }
    return { all: commands + files + sessions, commands, files, sessions };
  }, [allItems, searchQuery]);

  const { rankedItems, totalMatched } = useMemo(() => {
    const scoped =
      effectiveMode === 'all'
        ? allItems
        : allItems.filter((item) => item.bucket === effectiveMode);

    if (!searchQuery) {
      const activeOnly = scoped.filter((item) => !item.archived);
      return {
        rankedItems: activeOnly.slice(0, MAX_PALETTE_RESULTS).map<RankedPaletteItem>((item) => ({
          item,
          labelMatches: [],
          detailMatches: [],
          score: 0,
        })),
        totalMatched: activeOnly.length,
      };
    }

    const scored: { entry: RankedPaletteItem; idx: number }[] = [];
    for (let idx = 0; idx < scoped.length; idx += 1) {
      const item = scoped[idx];
      const labelHit = fuzzyMatch(searchQuery, item.label);
      const detailHit = item.detail ? fuzzyMatch(searchQuery, item.detail) : null;
      // For files, also match against full relative path (e.g. `src/App.tsx` or `components/Modal`)
      const fullPathHit =
        item.bucket === 'files' && item.keywords ? fuzzyMatch(searchQuery, item.keywords) : null;
      const metaHit =
        !labelHit && !detailHit && !fullPathHit
          ? fuzzyMatch(searchQuery, `${item.group} ${item.keywords ?? ''}`)
          : null;

      if (!labelHit && !detailHit && !fullPathHit && !metaHit) continue;

      let bestScore = 0;
      if (labelHit) bestScore = Math.max(bestScore, labelHit.score + 400);
      if (fullPathHit) bestScore = Math.max(bestScore, fullPathHit.score + 200);
      if (detailHit) bestScore = Math.max(bestScore, detailHit.score);
      if (metaHit) bestScore = Math.max(bestScore, metaHit.score - 400);
      if (item.archived) bestScore -= 600;

      // Compute highlight indices cleanly on label and detail
      let labelMatches = labelHit?.matches ?? [];
      let detailMatches = detailHit?.matches ?? [];

      if (!labelMatches.length && !detailMatches.length && fullPathHit && item.keywords) {
        const { dir } = splitFilePath(item.keywords);
        const dirLen = dir ? dir.length : 0;
        const nameStart = dir ? dirLen + 1 : 0;
        const nextLabel: number[] = [];
        const nextDetail: number[] = [];
        for (const pos of fullPathHit.matches) {
          if (dir && pos < dirLen) {
            nextDetail.push(pos);
          } else if (pos >= nameStart) {
            nextLabel.push(pos - nameStart);
          }
        }
        labelMatches = nextLabel;
        detailMatches = nextDetail;
      }

      scored.push({
        entry: {
          item,
          labelMatches,
          detailMatches,
          score: bestScore,
        },
        idx,
      });
    }

    scored.sort((a, b) => {
      if (b.entry.score !== a.entry.score) return b.entry.score - a.entry.score;
      return a.idx - b.idx;
    });

    const localEntries = scored.slice(0, MAX_PALETTE_RESULTS).map((s) => s.entry);

    // Merge cross-session transcript search hits (deduping title hits already in local results)
    if (
      remoteHits.length > 0 &&
      (effectiveMode === 'all' || effectiveMode === 'sessions') &&
      searchQuery.length >= 2
    ) {
      const localSessionIds = new Set<string>();
      for (const entry of localEntries) {
        if (entry.item.id.startsWith(`sess_${activeServerId}_`)) {
          localSessionIds.add(entry.item.id.slice(`sess_${activeServerId}_`.length));
        }
      }

      const remoteEntries: RankedPaletteItem[] = [];
      for (const hit of remoteHits) {
        if (hit.match_source === 'title' && localSessionIds.has(hit.session_id)) {
          continue;
        }
        const label = hit.title || `Thread ${hit.session_id.slice(0, 8)}`;
        const snippet = hit.snippet || '';
        const isMsg = hit.match_source === 'message';
        const labelMatches =
          fuzzyMatch(searchQuery, label)?.matches ?? findSubstringMatchIndices(label, searchQuery);
        const detailMatches = findSubstringMatchIndices(snippet, searchQuery);

        remoteEntries.push({
          item: {
            id: `remote_${hit.match_source}_${activeServerId}_${hit.session_id}_${hit.seq}`,
            bucket: 'sessions',
            group: isMsg ? '消息' : 'Threads',
            label,
            detail: snippet || undefined,
            badgeTone: isMsg ? 'accent' : undefined,
            icon: isMsg ? MessageSquareText : MessageSquare,
            run: () => {
              setActiveModal(null);
              void selectSession(activeServerId, hit.session_id);
            },
          },
          labelMatches,
          detailMatches,
          score: 0,
        });
      }

      const reservedRemote = remoteEntries.slice(0, Math.min(remoteEntries.length, 20));
      const localBudget = Math.max(0, MAX_PALETTE_RESULTS - reservedRemote.length);
      const combined = [...localEntries.slice(0, localBudget), ...reservedRemote];
      return {
        rankedItems: combined,
        totalMatched: scored.length + remoteEntries.length,
      };
    }

    return {
      rankedItems: localEntries,
      totalMatched: scored.length,
    };
  }, [allItems, effectiveMode, searchQuery, remoteHits, activeServerId, setActiveModal, selectSession]);

  useEffect(() => {
    setSelectedIndex(0);
    navOriginRef.current = 'keyboard';
  }, [query, effectiveMode]);

  // Keep active row visible when navigating with ArrowUp / ArrowDown
  useEffect(() => {
    if (navOriginRef.current !== 'keyboard') return;
    const node = itemRefs.current.get(selectedIndex);
    node?.scrollIntoView({ block: 'nearest' });
  }, [selectedIndex, rankedItems]);

  const selectModeChip = (next: PaletteMode) => {
    setMode(next);
    // Strip any leading mode prefix character so the chip takes clean effect
    setQuery((prev) => prev.replace(/^\s*[>@#]/, ''));
    inputRef.current?.focus();
  };

  const cycleMode = (delta: 1 | -1) => {
    const curIdx = MODE_ORDER.indexOf(effectiveMode);
    const nextMode = MODE_ORDER[(curIdx + delta + MODE_ORDER.length) % MODE_ORDER.length];
    selectModeChip(nextMode);
  };

  const placeholder =
    effectiveMode === 'files'
      ? 'Quick open workspace file… (Enter to preview, Shift+Enter to @mention)'
      : effectiveMode === 'commands'
        ? 'Run a command, toggle panel, or switch theme…'
        : effectiveMode === 'sessions'
          ? 'Jump to a thread across all machines…'
          : 'Search commands (>), files (@), threads (#), or workspaces…';

  return (
    <div
      className="fixed inset-0 z-50 flex items-start justify-center bg-[var(--bg-overlay)] px-4 pt-[10vh] backdrop-blur-[2px]"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) setActiveModal(null);
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-label="Command Palette"
        className="flex w-full max-w-2xl flex-col overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-[var(--shadow-popover)]"
      >
        {/* Search Input */}
        <div className="flex items-center gap-2.5 border-b border-[var(--border-subtle)] px-4 py-3">
          <Search className="h-4 w-4 shrink-0 text-[var(--ink-faint)]" />
          <input
            ref={inputRef}
            autoFocus
            aria-label="Command palette search"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            {...paletteIme.compositionProps}
            onKeyDown={(e) => {
              if (paletteIme.isComposing(e)) return;
              if (e.key === 'Tab') {
                e.preventDefault();
                cycleMode(e.shiftKey ? -1 : 1);
              } else if (e.key === 'ArrowDown') {
                e.preventDefault();
                navOriginRef.current = 'keyboard';
                setSelectedIndex((i) => (rankedItems.length ? (i + 1) % rankedItems.length : 0));
              } else if (e.key === 'ArrowUp') {
                e.preventDefault();
                navOriginRef.current = 'keyboard';
                setSelectedIndex((i) =>
                  rankedItems.length ? (i - 1 + rankedItems.length) % rankedItems.length : 0
                );
              } else if (e.key === 'Enter' && rankedItems[selectedIndex]) {
                e.preventDefault();
                const target = rankedItems[selectedIndex].item;
                if (e.shiftKey && target.secondaryAction) {
                  target.secondaryAction.run();
                } else {
                  target.run();
                }
              } else if (e.key === 'Escape') {
                e.preventDefault();
                e.stopPropagation();
                setActiveModal(null);
              }
            }}
            placeholder={placeholder}
            className="flex-1 bg-transparent text-[13.5px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:outline-none"
          />
          <kbd className="rounded border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-1.5 py-0.5 font-mono text-[10.5px] text-[var(--ink-faint)]">
            ESC
          </kbd>
        </div>

        {/* Mode / Prefix Chips */}
        <div
          role="tablist"
          aria-label="Palette scope"
          className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/55 px-3 py-1.5"
        >
          <div className="flex items-center gap-1">
            {MODE_CHIPS.map((chip) => {
              const active = effectiveMode === chip.id;
              const count = bucketCounts[chip.id];
              return (
                <button
                  key={chip.id}
                  type="button"
                  role="tab"
                  aria-selected={active}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => selectModeChip(chip.id)}
                  className={`inline-flex items-center gap-1 rounded-lg px-2.5 py-1 text-[11.5px] font-medium transition ${
                    active
                      ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)] ring-1 ring-[var(--border-subtle)]'
                      : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
                  }`}
                >
                  {chip.prefix && (
                    <span className="font-mono text-[10.5px] text-[var(--ink-faint)]">
                      {chip.prefix}
                    </span>
                  )}
                  <span>{chip.label}</span>
                  <span className="font-mono text-[10px] text-[var(--ink-faint)]">{count}</span>
                </button>
              );
            })}
          </div>
          <span className="hidden text-[10.5px] text-[var(--ink-faint)] sm:inline">
            Tab to switch scope
          </span>
        </div>

        {/* Ranked List */}
        <div
          role="listbox"
          aria-label="Palette results"
          className="max-h-[388px] overflow-y-auto px-1.5 pt-1.5 pb-2.5"
        >
          {rankedItems.map((entry, idx) => {
            const { item, labelMatches, detailMatches } = entry;
            const Icon = item.icon;
            const isSelected = idx === selectedIndex;
            const shortcut = item.shortcutId ? SHORTCUT_BY_ID[item.shortcutId] : undefined;
            const chordTokens = shortcut ? formatChordTokens(shortcut.chord, isMac) : [];

            return (
              <div
                key={item.id}
                className={`group flex w-full items-center gap-1 rounded-xl transition ${
                  isSelected
                    ? 'bg-[var(--bg-surface-hover)] text-[var(--ink-primary)]'
                    : 'text-[var(--ink-secondary)]'
                }`}
                onMouseMove={() => {
                  if (selectedIndex !== idx) {
                    navOriginRef.current = 'pointer';
                    setSelectedIndex(idx);
                  }
                }}
              >
                <button
                  ref={(el) => {
                    if (el) itemRefs.current.set(idx, el);
                    else itemRefs.current.delete(idx);
                  }}
                  type="button"
                  role="option"
                  aria-selected={isSelected}
                  title={item.titleTooltip}
                  onClick={item.run}
                  className="flex min-w-0 flex-1 items-center justify-between gap-3 px-3 py-2 text-left text-[12.5px] leading-normal focus:outline-none"
                >
                  <div className="flex min-w-0 items-center gap-2.5">
                    <Icon
                      className={`h-4 w-4 shrink-0 ${
                        item.badgeTone === 'warn'
                          ? 'text-[var(--warn)]'
                          : item.badgeTone === 'accent'
                            ? 'text-[var(--accent)]'
                            : 'text-[var(--ink-muted)]'
                      }`}
                      strokeWidth={1.75}
                    />
                    <div className="min-w-0">
                      <div className="truncate font-medium leading-snug">
                        <HighlightedText text={item.label} matches={labelMatches} />
                      </div>
                      {item.detail && (
                        <div className="mt-0.5 truncate text-[11px] leading-snug text-[var(--ink-faint)]">
                          <HighlightedText text={item.detail} matches={detailMatches} />
                        </div>
                      )}
                    </div>
                  </div>

                  <div className="flex shrink-0 items-center gap-1.5">
                    {chordTokens.length > 0 && (
                      <span className="inline-flex items-center gap-0.5">
                        {chordTokens.map((tok, i) => (
                          <kbd
                            key={`${item.id}_k_${i}`}
                            className="inline-flex min-w-[18px] items-center justify-center rounded border border-[var(--border-card)] bg-[var(--bg-surface)] px-1 py-0.5 font-mono text-[10px] leading-none text-[var(--ink-muted)]"
                          >
                            {tok}
                          </kbd>
                        ))}
                      </span>
                    )}
                    <span
                      className={`shrink-0 rounded px-1.5 py-0.5 text-[10px] font-medium ${
                        item.badgeTone === 'warn'
                          ? 'bg-[var(--warn-soft)] text-[var(--warn)]'
                          : item.badgeTone === 'accent'
                            ? 'bg-[var(--accent-soft)] text-[var(--accent-ink)]'
                            : 'bg-[var(--bg-surface-subtle)] text-[var(--ink-faint)]'
                      }`}
                    >
                      {item.group}
                    </span>
                  </div>
                </button>

                {item.secondaryAction && (
                  <button
                    type="button"
                    title={item.secondaryAction.title}
                    aria-label={`Mention ${item.label}`}
                    onClick={(e) => {
                      e.stopPropagation();
                      item.secondaryAction?.run();
                    }}
                    className="mr-2 flex h-6 shrink-0 items-center gap-0.5 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 text-[10.5px] font-medium text-[var(--ink-muted)] opacity-75 transition hover:border-[var(--border-strong)] hover:text-[var(--ink-primary)] hover:opacity-100"
                  >
                    <AtSign className="h-3 w-3" />
                  </button>
                )}
              </div>
            );
          })}

          {rankedItems.length === 0 && (
            <div className="py-9 text-center text-[12.5px] text-[var(--ink-faint)]">
              {effectiveMode === 'files'
                ? 'No matching files in the active workspace.'
                : 'No matching commands, files, or threads.'}
            </div>
          )}
        </div>

        {/* Live Result Count & Navigation Footer */}
        <div className="flex shrink-0 items-center justify-between gap-2 border-t border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/55 px-4 py-2 text-[11px] text-[var(--ink-faint)]">
          <div className="flex items-center gap-2">
            <span data-testid="palette-result-count">
              {totalMatched > MAX_PALETTE_RESULTS
                ? `Showing ${rankedItems.length} of ${totalMatched} matches`
                : `${totalMatched} ${totalMatched === 1 ? 'result' : 'results'}`}
            </span>
            {remoteSearching && (
              <span className="inline-flex items-center gap-1 text-[10.5px] text-[var(--ink-muted)]">
                <Loader2 className="h-3 w-3 animate-spin" />
                <span>检索消息中…</span>
              </span>
            )}
          </div>
          <div className="flex items-center gap-3">
            <span>↑↓ Navigate</span>
            <span>↵ Open</span>
            {effectiveMode === 'files' && <span>⇧↵ @Mention</span>}
            <span>Tab Scope</span>
          </div>
        </div>
      </div>
    </div>
  );
}
