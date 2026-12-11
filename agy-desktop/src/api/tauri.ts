import type {
  AppPreferences,
  AppPreferencesPatch,
  BridgeHttpRequest,
  BridgeHttpResponse,
  BridgeUploadRequest,
  BridgeUploadResponse,
  ClipboardAttachment,
  FileDialogFilter,
  LocalBridgeInfo,
  NativeNotificationPayload,
  PtySpawnRequest,
  PtySpawnResponse,
  RemoteServerProfile,
  SaveRemoteServerInput,
  TrayBadgePayload,
  WindowsProxyStatus,
} from '../types/models';

export interface BridgeWsConnectRequest {
  server_id: string;
  ws_url: string;
  token: string;
  bypass_proxy?: boolean;
}

export interface BridgeWsEventPayload {
  server_id: string;
  data: string;
}

export interface BridgeWsStatePayload {
  server_id: string;
  state: string;
  error?: string | null;
  code?: number | null;
  reason?: string | null;
}

export interface PtyOutputPayload {
  pty_id: string;
  data: string;
}

export interface PtyExitPayload {
  pty_id: string;
  code?: number | null;
}

export type UnlistenFn = () => void;

export function isTauri(): boolean {
  return (
    typeof window !== 'undefined' &&
    ('__TAURI_INTERNALS__' in window || '__TAURI__' in window)
  );
}

export function isDemoMode(): boolean {
  if (typeof window === 'undefined') return false;
  const params = new URLSearchParams(window.location.search);
  return params.get('demo') === '1' || params.get('demo') === 'true';
}

// --- Browser fallback event bus & storage ---
type BrowserEventMap = {
  'bridge-ws-event': BridgeWsEventPayload;
  'bridge-ws-state': BridgeWsStatePayload;
  'windows-proxy-changed': WindowsProxyStatus;
  'pty-output': PtyOutputPayload;
  'pty-exit': PtyExitPayload;
  'tray-open-pairing': Record<string, never>;
};

const browserListeners = new Map<string, Set<(payload: unknown) => void>>();
const browserSockets = new Map<string, WebSocket>();
const browserPtyState = new Map<string, { cwd: string; shell: string; lineBuf: string }>();

function emitBrowserEvent<K extends keyof BrowserEventMap>(event: K, payload: BrowserEventMap[K]) {
  const set = browserListeners.get(event);
  if (!set) return;
  for (const fn of set) {
    try {
      fn(payload);
    } catch {
      // keep bus resilient
    }
  }
}

async function tauriInvoke<T>(cmd: string, args?: Record<string, unknown>): Promise<T> {
  const mod = await import('@tauri-apps/api/core');
  return mod.invoke<T>(cmd, args);
}

async function tauriListen<K extends keyof BrowserEventMap>(
  event: K,
  handler: (payload: BrowserEventMap[K]) => void
): Promise<UnlistenFn> {
  if (isTauri()) {
    const mod = await import('@tauri-apps/api/event');
    return mod.listen<BrowserEventMap[K]>(event, (ev) => handler(ev.payload));
  }
  let set = browserListeners.get(event);
  if (!set) {
    set = new Set();
    browserListeners.set(event, set);
  }
  const wrapped = handler as (payload: unknown) => void;
  set.add(wrapped);
  return () => {
    set?.delete(wrapped);
  };
}

const PREFS_STORAGE_KEY = 'agy_desktop_prefs_v1';
const REMOTE_SERVERS_STORAGE_KEY = 'agy_desktop_remote_servers_v1';

// --- Exact Tauri IPC Commands (matches @desktop-rust #8) ---

export async function getLocalBridgeInfo(): Promise<LocalBridgeInfo> {
  if (isTauri()) {
    return tauriInvoke<LocalBridgeInfo>('get_local_bridge_info');
  }
  return {
    status: isDemoMode() ? 'running' : 'stopped',
    local_url: 'http://127.0.0.1:18787',
    remote_url: 'http://100.64.18.42:8787',
    remote_urls: ['http://100.64.18.42:8787', 'http://192.168.1.50:8787'],
    token: 'agyb_demo_local_token_9f2a4c',
    server_name: 'Workstation-Win11',
    pairing_uri:
      'agybridge://v1/pair?name=Workstation-Win11&url=http%3A%2F%2F100.64.18.42%3A8787&token=agyb_demo_local_token_9f2a4c',
    error: isDemoMode() ? null : 'Browser preview mode — connect a bridge or add ?demo=1',
  };
}

export async function restartLocalBridge(): Promise<LocalBridgeInfo> {
  if (isTauri()) {
    return tauriInvoke<LocalBridgeInfo>('restart_local_bridge');
  }
  return getLocalBridgeInfo();
}

export async function rotateLocalBridgeToken(): Promise<LocalBridgeInfo> {
  if (isTauri()) {
    return tauriInvoke<LocalBridgeInfo>('rotate_local_bridge_token');
  }
  const newToken = `agyb_rotated_${Math.random().toString(16).slice(2, 14)}`;
  return {
    status: 'running',
    local_url: 'http://127.0.0.1:18787',
    remote_url: 'http://100.64.18.42:8787',
    remote_urls: ['http://100.64.18.42:8787', 'http://192.168.1.50:8787'],
    token: newToken,
    server_name: 'Workstation-Win11',
    pairing_uri: `agybridge://v1/pair?name=Workstation-Win11&url=http%3A%2F%2F100.64.18.42%3A8787&token=${encodeURIComponent(newToken)}`,
    error: null,
  };
}

export async function listRemoteServers(): Promise<RemoteServerProfile[]> {
  if (isTauri()) {
    return tauriInvoke<RemoteServerProfile[]>('list_remote_servers');
  }
  try {
    const raw = localStorage.getItem(REMOTE_SERVERS_STORAGE_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? (parsed as RemoteServerProfile[]) : [];
  } catch {
    return [];
  }
}

export async function saveRemoteServer(server: SaveRemoteServerInput): Promise<RemoteServerProfile> {
  if (isTauri()) {
    return tauriInvoke<RemoteServerProfile>('save_remote_server', { server });
  }
  const existing = await listRemoteServers();
  const profile: RemoteServerProfile = {
    id: server.id || `srv_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`,
    name: server.name,
    url: server.url,
    token: server.token,
    bypass_proxy: server.bypass_proxy ?? true,
    added_at: new Date().toISOString(),
  };
  const next = [...existing.filter((s) => s.id !== profile.id), profile];
  try {
    localStorage.setItem(REMOTE_SERVERS_STORAGE_KEY, JSON.stringify(next));
  } catch {
    // ignore quota errors
  }
  return profile;
}

export async function deleteRemoteServer(id: string): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('delete_remote_server', { id });
    return;
  }
  const existing = await listRemoteServers();
  const next = existing.filter((s) => s.id !== id);
  try {
    localStorage.setItem(REMOTE_SERVERS_STORAGE_KEY, JSON.stringify(next));
  } catch {
    // ignore
  }
}

export async function bridgeHttpRequest(req: BridgeHttpRequest): Promise<BridgeHttpResponse> {
  if (isTauri()) {
    return tauriInvoke<BridgeHttpResponse>('bridge_http_request', { req });
  }
  const headers: Record<string, string> = {
    Accept: 'application/json',
  };
  if (req.token) {
    headers.Authorization = `Bearer ${req.token}`;
  }
  if (req.content_type) {
    headers['Content-Type'] = req.content_type;
  } else if (req.body !== undefined) {
    headers['Content-Type'] = 'application/json; charset=utf-8';
  }
  const resp = await fetch(req.url, {
    method: req.method,
    headers,
    body: req.method === 'GET' || req.method === 'HEAD' ? undefined : req.body,
  });
  const text = await resp.text();
  return {
    status: resp.status,
    body: text,
    content_type: resp.headers.get('content-type') || 'application/json',
  };
}

export async function bridgeUploadFile(req: BridgeUploadRequest): Promise<BridgeUploadResponse> {
  if (isTauri()) {
    return tauriInvoke<BridgeUploadResponse>('bridge_upload_file', { req });
  }
  const form = new FormData();
  const bytes = req.base64_data ? base64ToUint8Array(req.base64_data) : new Uint8Array();
  const blob = new Blob([bytes.buffer as ArrayBuffer], {
    type: req.mime_type || 'application/octet-stream',
  });
  form.append('file', blob, req.file_name || 'attachment.bin');
  const headers: Record<string, string> = {};
  if (req.token) {
    headers.Authorization = `Bearer ${req.token}`;
  }
  const resp = await fetch(req.url, {
    method: 'POST',
    headers,
    body: form,
  });
  return {
    status: resp.status,
    body: await resp.text(),
  };
}

export async function bridgeWsConnect(req: BridgeWsConnectRequest): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('bridge_ws_connect', { req });
    return;
  }
  await bridgeWsDisconnect(req.server_id);
  emitBrowserEvent('bridge-ws-state', { server_id: req.server_id, state: 'connecting' });
  try {
    const ws = new WebSocket(req.ws_url);
    browserSockets.set(req.server_id, ws);
    ws.onopen = () => {
      emitBrowserEvent('bridge-ws-state', { server_id: req.server_id, state: 'connected' });
    };
    ws.onmessage = (ev) => {
      if (typeof ev.data === 'string') {
        emitBrowserEvent('bridge-ws-event', { server_id: req.server_id, data: ev.data });
      }
    };
    ws.onerror = () => {
      emitBrowserEvent('bridge-ws-state', {
        server_id: req.server_id,
        state: 'reconnecting',
        error: 'WebSocket connection error',
      });
    };
    ws.onclose = (ev) => {
      if (browserSockets.get(req.server_id) === ws) {
        browserSockets.delete(req.server_id);
        emitBrowserEvent('bridge-ws-state', {
          server_id: req.server_id,
          state: ev.code === 4401 ? 'auth_error' : 'disconnected',
          error: ev.reason || (ev.code === 4401 ? 'token rotated' : null),
          code: ev.code,
          reason: ev.reason || null,
        });
      }
    };
  } catch (err) {
    emitBrowserEvent('bridge-ws-state', {
      server_id: req.server_id,
      state: 'unreachable',
      error: (err as Error).message,
    });
  }
}

export async function bridgeWsDisconnect(serverId: string): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('bridge_ws_disconnect', { server_id: serverId });
    return;
  }
  const existing = browserSockets.get(serverId);
  if (existing) {
    browserSockets.delete(serverId);
    try {
      existing.close();
    } catch {
      // ignore
    }
  }
}

export async function getWindowsProxyStatus(): Promise<WindowsProxyStatus> {
  if (isTauri()) {
    return tauriInvoke<WindowsProxyStatus>('get_windows_proxy_status');
  }
  return {
    enabled: true,
    server: '127.0.0.1:7897',
    override_list: 'localhost;127.*;10.*;172.16.*;192.168.*;<local>',
    auto_config_url: '',
    resolved_http: 'http://127.0.0.1:7897',
    resolved_https: 'http://127.0.0.1:7897',
    resolved_no_proxy: 'localhost,127.0.0.1,::1,10.*,172.16.*,192.168.*',
    source: 'wininet_registry',
  };
}

export async function pickFolderDialog(title?: string): Promise<string | null> {
  if (isTauri()) {
    return tauriInvoke<string | null>('pick_folder_dialog', { title });
  }
  return null;
}

export async function pickFilesDialog(
  multiple = true,
  filters?: FileDialogFilter[]
): Promise<string[]> {
  if (isTauri()) {
    return tauriInvoke<string[]>('pick_files_dialog', { multiple, filters });
  }
  return [];
}

export async function readClipboardAttachments(): Promise<ClipboardAttachment[]> {
  if (isTauri()) {
    return tauriInvoke<ClipboardAttachment[]>('read_clipboard_attachments');
  }
  return [];
}

export async function openInExplorer(path: string): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('open_in_explorer', { path });
  }
}

export async function openInTerminal(cwd: string, shell?: string): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('open_in_terminal', { cwd, shell });
  }
}

export async function openInEditor(path: string, editor?: string): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('open_in_editor', { path, editor });
  }
}

export async function launchAgyLogin(): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('launch_agy_login');
  }
}

export async function showNativeNotification(payload: NativeNotificationPayload): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('show_native_notification', { payload });
    return;
  }
  if (typeof Notification !== 'undefined' && Notification.permission === 'granted') {
    new Notification(payload.title, { body: payload.body, tag: payload.tag, icon: '/tern.svg' });
  }
}

export async function getAppPreferences(): Promise<AppPreferences> {
  if (isTauri()) {
    return tauriInvoke<AppPreferences>('get_app_preferences');
  }
  try {
    const raw = localStorage.getItem(PREFS_STORAGE_KEY);
    if (raw) {
      const parsed = JSON.parse(raw) as Partial<AppPreferences>;
      return {
        close_to_tray: parsed.close_to_tray ?? true,
        launch_at_login: parsed.launch_at_login ?? false,
        theme: parsed.theme ?? 'system',
      };
    }
  } catch {
    // ignore
  }
  return { close_to_tray: true, launch_at_login: false, theme: 'system' };
}

export async function setAppPreferences(prefs: AppPreferencesPatch): Promise<AppPreferences> {
  if (isTauri()) {
    return tauriInvoke<AppPreferences>('set_app_preferences', { prefs });
  }
  const current = await getAppPreferences();
  const next: AppPreferences = {
    close_to_tray: prefs.close_to_tray ?? current.close_to_tray,
    launch_at_login: prefs.launch_at_login ?? current.launch_at_login,
    theme: prefs.theme ?? current.theme,
  };
  try {
    localStorage.setItem(PREFS_STORAGE_KEY, JSON.stringify(next));
  } catch {
    // ignore
  }
  return next;
}

export async function updateTrayBadge(payload: TrayBadgePayload): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('update_tray_badge', { payload });
  }
}

export async function ptySpawn(req: PtySpawnRequest): Promise<PtySpawnResponse> {
  if (isTauri()) {
    return tauriInvoke<PtySpawnResponse>('pty_spawn', { req });
  }
  const ptyId = `demo_pty_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 5)}`;
  const shell = req.shell || 'powershell';
  browserPtyState.set(ptyId, { cwd: req.cwd, shell, lineBuf: '' });
  setTimeout(() => {
    const prompt =
      shell === 'cmd'
        ? `Microsoft Windows [Version 10.0.26100]\r\n${req.cwd}> `
        : `PowerShell 7.5.0 · ConPTY Ready\r\nPS ${req.cwd}> `;
    emitBrowserEvent('pty-output', { pty_id: ptyId, data: prompt });
  }, 30);
  return { pty_id: ptyId };
}

export async function ptyWrite(ptyId: string, data: string): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('pty_write', { req: { pty_id: ptyId, data } });
    return;
  }
  const st = browserPtyState.get(ptyId);
  if (!st) return;
  if (data === '\r' || data === '\n') {
    const cmd = st.lineBuf.trim();
    st.lineBuf = '';
    let output = '\r\n';
    if (cmd === 'git status') {
      output +=
        'On branch feat/windows-proxy\r\nChanges not staged for commit:\r\n  modified:   agy-bridge/internal/sysproxy/sysproxy_windows.go\r\n  modified:   agy-desktop/src/components/ChatCanvas.tsx\r\n';
    } else if (cmd === 'agy --version') {
      output += 'agy 1.5.21 (official CLI)\r\n';
    } else if (cmd === 'clear' || cmd === 'cls') {
      output = '\x1bc';
    } else if (cmd.length > 0) {
      output += `[preview shell] executed: ${cmd}\r\n`;
    }
    const prompt = st.shell === 'cmd' ? `${st.cwd}> ` : `PS ${st.cwd}> `;
    emitBrowserEvent('pty-output', { pty_id: ptyId, data: `${output}${prompt}` });
  } else if (data === '\x7f' || data === '\b') {
    if (st.lineBuf.length > 0) {
      st.lineBuf = st.lineBuf.slice(0, -1);
      emitBrowserEvent('pty-output', { pty_id: ptyId, data: '\b \b' });
    }
  } else {
    st.lineBuf += data;
    emitBrowserEvent('pty-output', { pty_id: ptyId, data });
  }
}

export async function ptyResize(ptyId: string, cols: number, rows: number): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('pty_resize', { req: { pty_id: ptyId, cols, rows } });
  }
}

export async function ptyKill(ptyId: string): Promise<void> {
  if (isTauri()) {
    await tauriInvoke<void>('pty_kill', { req: { pty_id: ptyId } });
    return;
  }
  if (browserPtyState.delete(ptyId)) {
    emitBrowserEvent('pty-exit', { pty_id: ptyId, code: 0 });
  }
}

// --- Typed Event Subscriptions ---

export const onBridgeWsEvent = (cb: (p: BridgeWsEventPayload) => void) =>
  tauriListen('bridge-ws-event', cb);

export const onBridgeWsState = (cb: (p: BridgeWsStatePayload) => void) =>
  tauriListen('bridge-ws-state', cb);

export const onWindowsProxyChanged = (cb: (p: WindowsProxyStatus) => void) =>
  tauriListen('windows-proxy-changed', cb);

export const onPtyOutput = (cb: (p: PtyOutputPayload) => void) => tauriListen('pty-output', cb);

export const onPtyExit = (cb: (p: PtyExitPayload) => void) => tauriListen('pty-exit', cb);

export const onTrayOpenPairing = (cb: () => void) => tauriListen('tray-open-pairing', () => cb());

// --- Window Controls (Tauri v2 borderless titlebar) ---

export async function minimizeWindow(): Promise<void> {
  if (!isTauri()) return;
  const { getCurrentWindow } = await import('@tauri-apps/api/window');
  await getCurrentWindow().minimize();
}

export async function toggleMaximizeWindow(): Promise<boolean> {
  if (!isTauri()) return false;
  const { getCurrentWindow } = await import('@tauri-apps/api/window');
  const win = getCurrentWindow();
  await win.toggleMaximize();
  return win.isMaximized();
}

export async function closeWindow(): Promise<void> {
  if (!isTauri()) return;
  const { getCurrentWindow } = await import('@tauri-apps/api/window');
  await getCurrentWindow().close();
}

export async function isWindowMaximized(): Promise<boolean> {
  if (!isTauri()) return false;
  const { getCurrentWindow } = await import('@tauri-apps/api/window');
  return getCurrentWindow().isMaximized();
}

export async function startWindowDragging(): Promise<void> {
  if (!isTauri()) return;
  const { getCurrentWindow } = await import('@tauri-apps/api/window');
  await getCurrentWindow().startDragging();
}

function base64ToUint8Array(base64: string): Uint8Array {
  const binary = atob(base64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

export function fileToBase64(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      const result = String(reader.result || '');
      const comma = result.indexOf(',');
      resolve(comma >= 0 ? result.slice(comma + 1) : result);
    };
    reader.onerror = () => reject(reader.error || new Error('Failed to read file'));
    reader.readAsDataURL(file);
  });
}
