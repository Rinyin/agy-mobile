export type ThemeMode = 'system' | 'light' | 'dark';
export type ResolvedTheme = 'light' | 'dark';

export type ConnectionState =
  | 'disconnected'
  | 'connecting'
  | 'connected'
  | 'reconnecting'
  | 'auth_error'
  | 'unreachable';

export type SessionStatus = 'idle' | 'running' | 'waiting_permission' | 'error';

export type RiskLevel = 'low' | 'high';

export type PromptMode = 'auto' | 'steer' | 'queue' | 'interrupt';

export type ProxyMode = 'system' | 'env' | 'manual' | 'direct';

export type RightPaneTab = 'diff' | 'files' | 'swarm';
export type RightPaneFilesSubTab = 'files' | 'git';

export type ModalKind =
  | null
  | 'settings'
  | 'ecosystem'
  | 'quota'
  | 'add-server'
  | 'pairing-qr'
  | 'new-session'
  | 'command-palette'
  | 'shortcuts';

// --- Tauri IPC Contracts (exact match with @desktop-rust #8) ---

export interface LocalBridgeInfo {
  status: string;
  local_url: string;
  remote_url: string;
  remote_urls?: string[];
  token: string;
  server_name: string;
  pairing_uri: string;
  error?: string | null;
}

export interface RemoteServerProfile {
  id: string;
  name: string;
  url: string;
  token: string;
  bypass_proxy: boolean;
  added_at: string;
}

export interface SaveRemoteServerInput {
  id?: string;
  name: string;
  url: string;
  token: string;
  bypass_proxy?: boolean;
}

export interface WindowsProxyStatus {
  enabled: boolean;
  server: string;
  override_list: string;
  auto_config_url: string;
  resolved_http: string;
  resolved_https: string;
  resolved_no_proxy: string;
  source: string;
  manual_has_credentials?: boolean;
}

export interface AppPreferences {
  close_to_tray: boolean;
  launch_at_login: boolean;
  theme: ThemeMode;
}

export interface AppPreferencesPatch {
  close_to_tray?: boolean;
  launch_at_login?: boolean;
  theme?: ThemeMode;
}

export interface BridgeHttpRequest {
  method: string;
  url: string;
  token: string;
  body?: string;
  content_type?: string;
  bypass_proxy?: boolean;
}

export interface BridgeHttpResponse {
  status: number;
  body: string;
  content_type: string;
}

export interface BridgeUploadRequest {
  url: string;
  token: string;
  file_path?: string;
  file_name?: string;
  mime_type?: string;
  base64_data?: string;
  bypass_proxy?: boolean;
}

export interface BridgeUploadResponse {
  status: number;
  body: string;
}

export interface NativeNotificationPayload {
  title: string;
  body: string;
  tag?: string;
  urgency?: 'normal' | 'high';
}

export interface TrayBadgePayload {
  running_count: number;
  pending_permissions: number;
}

export interface PtySpawnRequest {
  cwd: string;
  shell?: string;
  cols: number;
  rows: number;
}

export interface PtySpawnResponse {
  pty_id: string;
}

export interface FileDialogFilter {
  name: string;
  extensions: string[];
}

export interface ClipboardAttachment {
  file_name: string;
  mime_type: string;
  base64_data: string;
  file_path?: string | null;
}

export interface PatchSessionConfigRequest {
  model?: string;
  thinking_level?: string;
  mode?: string;
  auto_approve_all?: boolean;
}

export interface SystemPermissionsStatus {
  auto_approve_all: boolean;
}

// --- agy-bridge v1 REST & WS Models ---

export interface ProxyStatus {
  mode: ProxyMode;
  enabled: boolean;
  source: string;
  http_proxy: string;
  https_proxy: string;
  all_proxy: string;
  no_proxy: string;
  manual_url?: string;
  manual_no_proxy?: string;
  manual_has_credentials?: boolean;
  auto_config_url?: string;
  reload_pending: boolean;
  active_turns?: number;
  last_reloaded_at?: string;
  last_checked_at?: string;
  error?: string;
}

export interface UpdateProxyRequest {
  mode: ProxyMode;
  manual_url?: string;
  manual_no_proxy?: string;
  apply_now?: boolean;
}

export interface RecentModelConfig {
  model?: string;
  thinking_level?: string;
}

export interface SessionConfigTemplate {
  config_options?: ConfigOption[];
  modes?: ModeOption[];
  current_mode_id?: string | null;
}

export interface WarmPoolSlotStatus {
  pool: string;
  project_id: string;
  role: string;
  state: string;
  created_at: string;
  last_used_at: string;
}

export interface WarmPoolStatus {
  enabled: boolean;
  initial_idle: number;
  min_idle: number;
  max_overflow: number;
  hard_cap: number;
  ready_count: number;
  warming_count: number;
  paused_reason?: string;
  hits: number;
  inflight_hits: number;
  misses: number;
  evictions: number;
  slots: WarmPoolSlotStatus[];
}

export interface ServerInfo {
  server_name: string;
  bridge_version: string;
  agy_version: string;
  auth_status: string;
  agy_ready: boolean;
  db_epoch?: string;
  latest_seq: number;
  active_task_count: number;
  pending_permission_count: number;
  platform?: string;
  local_listen?: string;
  remote_listen?: string;
  proxy?: ProxyStatus | null;
  recent_config?: RecentModelConfig | null;
  config_template?: SessionConfigTemplate | null;
  available_commands?: SlashCommandItem[] | null;
  warm_pool?: WarmPoolStatus;
}

export interface ProjectSummary {
  id: string;
  name: string;
  path: string;
  git_branch: string;
  dirty_count: number;
  active_sessions: number;
}

export interface ContextUsage {
  used_tokens: number;
  context_window_size: number;
  raw_context_window_size: number;
  usage_percent: number;
  input_tokens: number;
  output_tokens: number;
  cached_read_tokens: number;
  cached_write_tokens: number;
  thought_tokens: number;
  total_tokens: number;
  updated_at: string;
}

export interface TurnMetrics {
  has_usage?: boolean;
  duration_ms: number;
  ttft_ms: number;
  generation_ms: number;
  input_tokens: number;
  output_tokens: number;
  thought_tokens: number;
  cached_read_tokens: number;
  cached_write_tokens: number;
  uncached_input_tokens: number;
  total_tokens: number;
  tps: number;
  generation_tps: number;
  cache_hit_percent: number;
  cache_saved_tokens: number;
}

export interface SessionMetrics {
  turn_count: number;
  total_input_tokens: number;
  total_output_tokens: number;
  total_thought_tokens: number;
  total_cached_read_tokens: number;
  total_cached_write_tokens: number;
  total_uncached_input_tokens: number;
  total_tokens: number;
  total_duration_ms: number;
  total_generation_ms: number;
  last_tps: number;
  last_generation_tps: number;
  avg_tps: number;
  avg_generation_tps: number;
  last_ttft_ms: number;
  last_cache_hit_percent: number;
  cache_hit_percent: number;
  samples?: SessionMetricSamples;
}

export interface SessionMetricSamples {
  overall_tokens: number;
  overall_ms: number;
  generation_tokens: number;
  generation_ms: number;
  prompt_tokens: number;
}

export interface SubagentInfo {
  id: string;
  tool_call_id: string;
  role: string;
  type_name: string;
  model: string;
  status: string;
  prompt: string;
  last_update: string;
  started_at: string;
  updated_at: string;
}

export interface SwarmMember {
  name: string;
  role: string;
  model: string;
  state: string;
  task: string;
  last_post_seq: number;
  last_post_time: string;
  conversation_id: string;
}

export interface SwarmThread {
  id: string;
  title: string;
  goal: string;
  tasks: string[];
}

export interface SwarmBoardMessage {
  seq: number;
  agent: string;
  text: string;
  time: string;
  kind: string;
}

export interface SwarmState {
  active: boolean;
  title: string;
  goal_title: string;
  goal_line: string;
  members: SwarmMember[];
  threads: SwarmThread[];
  messages: SwarmBoardMessage[];
  board_head: number;
  updated_at: string;
}

export interface AgentActivity {
  subagents: SubagentInfo[];
  swarm: SwarmState | null;
  updated_at: string;
}

export type AttentionState =
  | 'permission_pending'
  | 'error'
  | 'running'
  | 'unread_done'
  | 'idle';

export interface SessionReadResponse {
  session_id: string;
  last_read_seq: number;
  latest_seq: number;
  has_unread: boolean;
  pending_permission_count: number;
  attention_state: AttentionState;
}

export interface DiagnosticsSqliteStats {
  db_bytes: number;
  wal_bytes: number;
  session_count: number;
  event_count: number;
  pending_permissions: number;
}

export interface DiagnosticsSnapshot {
  bridge_version: string;
  db_epoch: string;
  uptime_sec: number;
  go_version: string;
  os: string;
  arch: string;
  agy_ready: boolean;
  warm_pool?: WarmPoolStatus | Record<string, unknown> | null;
  proxy?: ProxyStatus | null;
  sqlite?: DiagnosticsSqliteStats;
  ws_clients: number;
}

export interface SessionSummary {
  session_id: string;
  project_id: string;
  cwd: string;
  worktree_path?: string;
  pool: string;
  title: string;
  pinned?: boolean;
  pinned_at?: string;
  archived?: boolean;
  archived_at?: string;
  status: SessionStatus;
  model: string;
  thinking_level: string;
  mode: string;
  auto_approve_all?: boolean;
  parent_session_id?: string;
  branch_from_seq?: number;
  branch_label?: string;
  parked_waiting_subagents?: boolean;
  context_usage?: ContextUsage | null;
  metrics?: SessionMetrics | null;
  subagent_count: number;
  running_subagent_count: number;
  has_swarm: boolean;
  swarm_working_count: number;
  swarm_member_count: number;
  agent_activity?: AgentActivity | null;
  last_read_seq?: number;
  latest_seq?: number;
  has_unread?: boolean;
  pending_permission_count?: number;
  attention_state?: AttentionState;
  created_at: string;
  updated_at: string;
}

export interface CancelTurnRequest {
  clear_queue?: boolean;
  dispatch_queued?: boolean;
}

export interface CancelTurnResponse {
  cancelled?: boolean;
  last_user_message?: string;
  dispatched_queue_id?: string;
  dispatched_queued?: boolean;
  queued_prompts?: QueuedPromptItem[];
}

export interface RewindSessionRequest {
  target_seq: number;
  edit_text?: string;
  attachment_ids?: string[];
}

export interface RewindSessionResponse {
  session?: SessionSummary | null;
  rewound_to_seq: number;
  rewind_event_seq?: number;
  restored_text: string;
  turn_id?: string;
}

export interface ForkSessionRequest {
  up_to_seq?: number;
  title?: string;
  branch_label?: string;
  initial_prompt?: string;
}

export interface ForkSessionResponse {
  session: SessionSummary;
  branch_from_seq: number;
}

export interface SessionBranchesResponse {
  root_session_id: string;
  current_session_id: string;
  branches: SessionSummary[];
}

export interface BtwResponse {
  question: string;
  answer: string;
  duration_ms?: number;
  usage?: ContextUsage | null;
}

export interface BtwCardState {
  id: string;
  serverId?: string;
  sessionId: string;
  question: string;
  answer: string;
  status: 'loading' | 'done' | 'error';
  durationMs?: number;
  error?: string;
}

export interface ConfigOptionChoice {
  value: string;
  label: string;
  description: string;
}

export interface ConfigOption {
  id: string;
  name: string;
  category: string;
  current_value: string;
  options: ConfigOptionChoice[];
}

export interface ModeOption {
  id: string;
  name: string;
  description: string;
}

export interface SessionConfigOptions {
  config_options: ConfigOption[];
  modes: ModeOption[];
  current_mode_id: string | null;
  auto_approve_all?: boolean;
}

export interface SlashCommandItem {
  name: string;
  description: string;
  source?: 'session' | 'builtin';
}

export interface AttachmentSummary {
  attachment_id: string;
  kind: string;
  filename: string;
  mime_type: string;
  size: number;
  local_preview_url?: string;
}

export interface StagedAttachment {
  localId: string;
  filename: string;
  mimeType: string;
  sizeBytes: number;
  kind: 'image' | 'file';
  previewUrl?: string;
  file?: File;
  filePath?: string;
  uploadState: 'staged' | 'uploading' | 'uploaded' | 'failed';
  uploaded?: AttachmentSummary;
  error?: string;
}

export interface QueuedPromptItem {
  queue_id: string;
  session_id: string;
  text: string;
  attachments: AttachmentSummary[];
  position: number;
  created_at: string;
}

export interface PlanStep {
  id: string;
  title: string;
  status: string;
}

export type ToolCallStatus = 'running' | 'completed' | 'failed' | 'cancelled';

export interface EventEnvelope {
  seq: number;
  ts: string;
  session_id: string;
  type: string;
  payload: Record<string, unknown>;
}

export type ChatItem =
  | {
      kind: 'user_message';
      id: string;
      seq: number;
      timestamp: string;
      turnId: string;
      text: string;
      attachments: AttachmentSummary[];
    }
  | {
      kind: 'agent_message';
      id: string;
      seq: number;
      timestamp: string;
      text: string;
      isStreaming: boolean;
      streamStartedAtMs?: number;
      streamActiveDurationMs?: number;
      streamLastChunkAtMs?: number;
      turnMetrics?: TurnMetrics | null;
    }
  | {
      kind: 'thought_block';
      id: string;
      seq: number;
      timestamp: string;
      text: string;
      isStreaming: boolean;
    }
  | {
      kind: 'plan_card';
      id: string;
      seq: number;
      timestamp: string;
      steps: PlanStep[];
    }
  | {
      kind: 'tool_call';
      id: string;
      seq: number;
      timestamp: string;
      toolCallId: string;
      toolName: string;
      title: string;
      status: ToolCallStatus;
      inputSummary: string;
      output: string;
      diffPreview: string | null;
    }
  | {
      kind: 'diff_snippet';
      id: string;
      seq: number;
      timestamp: string;
      path: string;
      unifiedDiff: string;
    }
  | {
      kind: 'error_notice';
      id: string;
      seq: number;
      timestamp: string;
      errorCode: string;
      message: string;
    }
  | {
      kind: 'system_notice';
      id: string;
      seq: number;
      timestamp: string;
      message: string;
    };

export type ChatTimelineEntry =
  | {
      type: 'single';
      stableKey: string;
      item: ChatItem;
    }
  | {
      type: 'operation_group';
      stableKey: string;
      groupId: string;
      items: ChatItem[];
      isActive: boolean;
      isParked?: boolean;
    };

export interface PermissionOption {
  option_id: string;
  label: string;
  kind: string;
  security_warning?: string;
}

export interface PendingPermission {
  req_id: string;
  session_id: string;
  server_id: string;
  tool_name: string;
  title: string;
  summary: string;
  command_or_path: string;
  diff_preview: string | null;
  risk_level: RiskLevel;
  options: PermissionOption[];
  created_at: string;
}

// --- Files & Git ---

export interface PatchSessionMetaRequest {
  title?: string;
  pinned?: boolean;
  archived?: boolean;
}

export interface SyncTruncatedPayload {
  requested_after_seq: number;
  replayed_count: number;
  last_replayed_seq: number;
  latest_seq: number;
  db_epoch?: string;
  reason: string;
}

export interface IndexedFile {
  path: string;
  name: string;
  dir: string;
  is_dir?: boolean;
}

export interface ProjectFilesResponse {
  project_id: string;
  path: string;
  files: IndexedFile[];
  total: number;
  truncated: boolean;
}

export interface FileTreeEntry {
  name: string;
  path: string;
  is_dir: boolean;
  size: number;
  modified_at: string;
}

export interface FileTreeResponse {
  project_id: string;
  path: string;
  entries: FileTreeEntry[];
}

export interface FileContentResponse {
  project_id: string;
  path: string;
  content: string;
  is_binary: boolean;
  truncated: boolean;
  size: number;
  language: string;
  message: string;
}

export interface GitStatusEntry {
  path: string;
  status: string;
  staged: boolean;
  additions: number;
  deletions: number;
}

export interface GitStatusResponse {
  branch: string;
  ahead: number;
  behind: number;
  dirty_count?: number;
  clean?: boolean;
  staged: GitStatusEntry[];
  unstaged: GitStatusEntry[];
  untracked: GitStatusEntry[];
  total_additions: number;
  total_deletions: number;
}

export type DiffLineType = 'header' | 'context' | 'add' | 'delete';

export interface DiffLine {
  type: DiffLineType;
  oldLineNumber: number | null;
  newLineNumber: number | null;
  content: string;
}

export interface DiffHunk {
  header: string;
  lines: DiffLine[];
}

export interface GitDiffFile {
  path: string;
  oldPath: string | null;
  status: string;
  additions: number;
  deletions: number;
  hunks: DiffHunk[];
  rawPatch: string;
}

export interface GitDiffResponse {
  path: string;
  staged: boolean;
  diff: string;
  truncated?: boolean;
}

export interface GitShowResponse {
  hash: string;
  short_hash: string;
  author: string;
  email?: string;
  date: string;
  subject: string;
  message: string;
  body: string;
  stat: string;
  diff: string;
  truncated: boolean;
}

// --- Wave 2: Git Worktrees, Turn Checkpoints & Guarded Git Quick-Writes ---

export interface WorktreeInfo {
  path: string;
  slug: string;
  branch: string;
  head: string;
  is_main: boolean;
  managed: boolean;
  locked: boolean;
  dirty: boolean;
  dirty_count: number;
}

export interface WorktreeListResponse {
  project_id: string;
  worktrees: WorktreeInfo[];
  unsupported?: boolean;
}

export interface CreateWorktreeRequest {
  name: string;
  branch?: string;
  base_ref?: string;
  create_branch?: boolean;
}

export interface DeleteWorktreeResponse {
  removed: boolean;
  path: string;
}

export type CheckpointPhase = 'pre' | 'post' | 'pre_restore' | 'restore';

export interface CheckpointInfo {
  turn_id: string;
  ref: string;
  commit: string;
  base_commit: string;
  files_changed: number;
  additions: number;
  deletions: number;
  created_at: string;
  phase?: CheckpointPhase;
}

export interface CheckpointListResponse {
  session_id: string;
  checkpoints: CheckpointInfo[];
  unsupported?: boolean;
}

export interface CheckpointDiffResponse {
  turn_id: string;
  base_commit: string;
  commit: string;
  files_changed: number;
  additions: number;
  deletions: number;
  diff: string;
  truncated: boolean;
}

export interface CheckpointRestoreResponse {
  restored_turn_id: string;
  undo_turn_id: string;
  commit: string;
}

export interface GitBranchInfo {
  name: string;
  short_hash: string;
  upstream: string;
  current: boolean;
}

export interface GitBranchesResponse {
  current: string;
  detached: boolean;
  branches: GitBranchInfo[];
  unsupported?: boolean;
}

export interface GitCheckoutRequest {
  branch: string;
  create?: boolean;
  base_ref?: string;
  worktree_path?: string;
}

export interface GitCheckoutResponse {
  branch: string;
  status: GitStatusResponse;
}

export interface GitStageRequest {
  paths?: string[];
  all?: boolean;
  worktree_path?: string;
}

export interface GitDiscardRequest {
  paths: string[];
  worktree_path?: string;
}

export interface GitDiscardResponse {
  discarded: string[];
  status: GitStatusResponse;
}

export interface GitCommitRequest {
  message: string;
  worktree_path?: string;
}

export interface GitCommitResponse {
  commit: GitLogEntry;
  status: GitStatusResponse;
}

export interface CommitDiffState {
  hash: string;
  loading: boolean;
  data: GitShowResponse | null;
  error: string | null;
}

export interface PendingComposerInsert {
  text: string;
  nonce: number;
}

export type SessionSearchMatchSource = 'title' | 'message';

export interface SessionSearchHit {
  session_id: string;
  project_id: string;
  title: string;
  archived: boolean;
  pinned: boolean;
  match_source: SessionSearchMatchSource;
  seq: number;
  snippet: string;
  updated_at: string;
}

export interface SessionSearchResponse {
  query: string;
  results: SessionSearchHit[];
  truncated: boolean;
  unsupported?: boolean;
}

export interface UnsupportedServerCapabilities {
  worktrees?: boolean;
  checkpoints?: boolean;
  gitBranches?: boolean;
  sessionSearch?: boolean;
}

export interface GitLogEntry {
  hash: string;
  short_hash: string;
  author: string;
  date: string;
  message: string;
}

// --- Quota & Ecosystem & Pairing ---

export interface QuotaTier {
  name: string;
  id: string;
  upgrade_uri: string;
}

export interface QuotaBucket {
  id: string;
  name: string;
  description: string;
  window: string;
  remaining_fraction: number;
  remaining_percent: number;
  reset_time: string;
}

export interface QuotaGroup {
  name: string;
  description: string;
  buckets: QuotaBucket[];
}

export interface QuotaCredits {
  available: boolean;
  remaining_credits: number;
}

export interface QuotaSnapshot {
  available: boolean;
  unavailable_reason: string;
  tier: QuotaTier | null;
  description: string;
  groups: QuotaGroup[];
  credits: QuotaCredits;
  fetched_at: string;
}

export interface McpServerItem {
  name: string;
  transport: string;
  command_or_url: string;
  enabled: boolean;
  status: string;
  raw_line: string;
}

export interface McpListResponse {
  available: boolean;
  servers: McpServerItem[];
  raw_output?: string;
  unavailable_reason?: string;
}

export interface AddMcpServerRequest {
  name: string;
  transport: 'stdio' | 'http' | 'sse';
  command?: string;
  args?: string[];
  url?: string;
  env?: Record<string, string>;
  headers?: Record<string, string>;
}

export interface PluginItem {
  name: string;
  version: string;
  description: string;
  enabled: boolean;
  marketplace: string;
  source: string;
}

export interface PluginListResponse {
  available: boolean;
  plugins: PluginItem[];
  unavailable_reason?: string;
}

export interface AgentItem {
  name: string;
  description: string;
  source: string;
}

export interface AgentListResponse {
  available: boolean;
  agents: AgentItem[];
  raw_output?: string;
  unavailable_reason?: string;
}

export interface PairingInfo {
  server_name: string;
  url: string;
  urls?: string[];
  listen: string;
  local_listen: string;
  tailscale_ip: string;
  private_ip: string;
}

export interface PairingRotateResponse {
  raw_token: string;
  sha256: string;
  pairing_uri: string;
  url: string;
  urls?: string[];
  server_name: string;
}

// --- Managed Machine/Server Node (Local + Remote) ---

export interface ManagedServer {
  id: string; // 'local' for This PC, or remote profile id
  isLocal: boolean;
  name: string;
  baseUrl: string; // HTTP base URL used for requests (127.0.0.1 for local)
  remoteUrl: string; // Display / mobile pairing URL
  remoteUrls?: string[]; // All reachable Tailscale + physical LAN URLs for quick QR switching
  token: string;
  bypassProxy: boolean;
  pairingUri: string;
  connectionState: ConnectionState;
  latencyMs: number | null;
  platform: string;
  info: ServerInfo | null;
  proxyStatus: ProxyStatus | null;
  lastAckedSeq: number;
  error: string | null;
}

export interface ParentSessionBreadcrumb {
  serverId: string;
  sessionId: string;
  title: string;
}

export interface ToastNotice {
  id: string;
  kind: 'info' | 'success' | 'warning' | 'error';
  title: string;
  detail?: string;
}
