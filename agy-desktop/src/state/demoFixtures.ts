import type {
  AgentActivity,
  AgentItem,
  EventEnvelope,
  FileContentResponse,
  FileTreeEntry,
  GitLogEntry,
  GitStatusResponse,
  ManagedServer,
  McpServerItem,
  PendingPermission,
  PluginItem,
  ProjectSummary,
  ProxyStatus,
  QueuedPromptItem,
  QuotaSnapshot,
  SessionConfigOptions,
  SessionSummary,
  SlashCommandItem,
} from '../types/models';

export const DEMO_PROXY_LOCAL: ProxyStatus = {
  mode: 'system',
  enabled: true,
  source: 'wininet_registry',
  http_proxy: 'http://127.0.0.1:7897',
  https_proxy: 'http://127.0.0.1:7897',
  all_proxy: '',
  no_proxy: 'localhost,127.0.0.1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,100.64.0.0/10,*.local',
  reload_pending: false,
  active_turns: 1,
  last_reloaded_at: new Date(Date.now() - 8 * 60_000).toISOString(),
  last_checked_at: new Date().toISOString(),
};

export const DEMO_PROXY_REMOTE: ProxyStatus = {
  mode: 'direct',
  enabled: false,
  source: 'env',
  http_proxy: '',
  https_proxy: '',
  all_proxy: '',
  no_proxy: 'localhost,127.0.0.1,::1',
  reload_pending: false,
  active_turns: 1,
};

export const DEMO_SERVERS: ManagedServer[] = [
  {
    id: 'local',
    isLocal: true,
    name: 'This PC (Workstation-Win11)',
    baseUrl: 'http://127.0.0.1:18787',
    remoteUrl: 'http://100.64.18.42:8787',
    remoteUrls: ['http://100.64.18.42:8787', 'http://192.168.1.50:8787'],
    token: 'agyb_demo_local_token_9f2a4c',
    bypassProxy: true,
    pairingUri:
      'agybridge://v1/pair?name=Workstation-Win11&url=http%3A%2F%2F100.64.18.42%3A8787&token=agyb_demo_local_token_9f2a4c',
    connectionState: 'connected',
    latencyMs: 2,
    platform: 'windows/amd64',
    info: {
      server_name: 'Workstation-Win11',
      bridge_version: '1.1.0',
      agy_version: '1.5.21',
      auth_status: 'authenticated',
      agy_ready: true,
      latest_seq: 128,
      active_task_count: 1,
      pending_permission_count: 1,
      platform: 'windows/amd64',
      local_listen: '127.0.0.1:18787',
      remote_listen: '100.64.18.42:8787',
      proxy: DEMO_PROXY_LOCAL,
    },
    proxyStatus: DEMO_PROXY_LOCAL,
    lastAckedSeq: 128,
    error: null,
  },
  {
    id: 'srv_linux_gpu',
    isLocal: false,
    name: 'ubuntu-gpu-01',
    baseUrl: 'http://100.64.0.14:8787',
    remoteUrl: 'http://100.64.0.14:8787',
    token: 'agyb_demo_remote_linux',
    bypassProxy: true,
    pairingUri: '',
    connectionState: 'connected',
    latencyMs: 18,
    platform: 'linux/amd64',
    info: {
      server_name: 'ubuntu-gpu-01',
      bridge_version: '1.1.0',
      agy_version: '1.5.21',
      auth_status: 'authenticated',
      agy_ready: true,
      latest_seq: 42,
      active_task_count: 1,
      pending_permission_count: 0,
      platform: 'linux/amd64',
      remote_listen: '100.64.0.14:8787',
      proxy: DEMO_PROXY_REMOTE,
    },
    proxyStatus: DEMO_PROXY_REMOTE,
    lastAckedSeq: 42,
    error: null,
  },
];

export const DEMO_PROJECTS_BY_SERVER: Record<string, ProjectSummary[]> = {
  local: [
    {
      id: 'proj_agy',
      name: 'agy-mobile',
      path: 'C:\\Users\\dev\\workspace\\agy-mobile',
      git_branch: 'feat/windows-desktop',
      dirty_count: 4,
      active_sessions: 1,
    },
    {
      id: 'proj_api',
      name: 'cloud-gateway',
      path: 'C:\\Users\\dev\\workspace\\cloud-gateway',
      git_branch: 'main',
      dirty_count: 0,
      active_sessions: 0,
    },
  ],
  srv_linux_gpu: [
    {
      id: 'proj_trainer',
      name: 'eval-harness',
      path: '/home/dev/eval-harness',
      git_branch: 'exp/v2-bench',
      dirty_count: 2,
      active_sessions: 1,
    },
  ],
};

export const DEMO_AGENT_ACTIVITY: AgentActivity = {
  subagents: [
    {
      id: 'sub_wininet',
      tool_call_id: 'call_sub_1',
      role: 'wininet-verifier',
      type_name: 'verifier',
      model: 'gemini-2.5-pro',
      status: 'completed',
      prompt: 'Verify WinINET proxy override parsing for <local> and IPv4 wildcards',
      last_update: 'All 14 proxy parsing test vectors passed.',
      started_at: new Date(Date.now() - 4 * 60_000).toISOString(),
      updated_at: new Date(Date.now() - 1 * 60_000).toISOString(),
    },
    {
      id: 'sub_ui_audit',
      tool_call_id: 'call_sub_2',
      role: 'perf-auditor',
      type_name: 'generalist',
      model: 'claude-sonnet-4-5',
      status: 'running',
      prompt: 'Inspect React streaming batcher frame timings under 500 chunk/sec burst',
      last_update: 'Benchmarking rAF 30ms coalescing path...',
      started_at: new Date(Date.now() - 90_000).toISOString(),
      updated_at: new Date(Date.now() - 5_000).toISOString(),
    },
  ],
  swarm: {
    active: true,
    title: 'Windows Desktop Release',
    goal_title: 'Ship ToS-compliant Windows Desktop & System Proxy Sync',
    goal_line: 'Zero TUN mode required; automatic WinINET + PAC injection into official agy',
    members: [
      {
        name: 'bridge-core',
        role: 'Go Bridge',
        model: 'gemini-2.5-pro',
        state: 'waiting',
        task: 'sysproxy_windows.go & ecosystem endpoints',
        last_post_seq: 14,
        last_post_time: '2m ago',
        conversation_id: 'sess_worker_bridge',
      },
      {
        name: 'desktop-rust',
        role: 'Tauri v2',
        model: 'claude-sonnet-4-5',
        state: 'working',
        task: 'DPAPI vault, ConPTY & WinINET registry watcher',
        last_post_seq: 17,
        last_post_time: '25s ago',
        conversation_id: 'sess_worker_rust',
      },
      {
        name: 'desktop-ui',
        role: 'React UI',
        model: 'gemini-2.5-pro',
        state: 'working',
        task: 'Soft Codex-inspired layout & xterm drawer',
        last_post_seq: 18,
        last_post_time: 'just now',
        conversation_id: 'sess_worker_ui',
      },
      {
        name: 'proxy-audit',
        role: 'Verifier',
        model: 'gemini-2.5-flash',
        state: 'killed',
        task: 'Completed PAC & WinINET regression audit',
        last_post_seq: 12,
        last_post_time: '9m ago',
        conversation_id: 'sess_worker_audit',
      },
    ],
    threads: [
      {
        id: 't1',
        title: 'Proxy Auto-Injection',
        goal: 'Honor 127.0.0.1:7897 without TUN driver',
        tasks: ['Read HKCU Internet Settings', 'Convert ProxyOverride to NO_PROXY', 'Idle reload'],
      },
    ],
    messages: [
      {
        seq: 14,
        agent: 'bridge-core',
        text: 'Landed sysproxy_windows.go — WinINET + PAC resolution verified against live agy.',
        time: '14:12',
        kind: 'post',
      },
      {
        seq: 17,
        agent: 'desktop-rust',
        text: 'Locked Tauri v2 IPC snake_case contract + DPAPI vault & ConPTY commands.',
        time: '14:15',
        kind: 'post',
      },
    ],
    board_head: 18,
    updated_at: new Date().toISOString(),
  },
  updated_at: new Date().toISOString(),
};

export const DEMO_SESSIONS_BY_SERVER: Record<string, SessionSummary[]> = {
  local: [
    {
      session_id: 'sess_proxy_01',
      project_id: 'proj_agy',
      cwd: 'C:\\Users\\dev\\workspace\\agy-mobile',
      pool: 'standard',
      title: 'Windows System Proxy auto-injection & soft UI polish',
      status: 'waiting_permission',
      model: 'claude-sonnet-4-5',
      thinking_level: 'medium',
      mode: 'default',
      context_usage: {
        used_tokens: 148_400,
        context_window_size: 524_288,
        raw_context_window_size: 1_048_576,
        usage_percent: 28.31,
        input_tokens: 112_000,
        output_tokens: 14_200,
        cached_read_tokens: 89_500,
        cached_write_tokens: 8_400,
        thought_tokens: 22_200,
        total_tokens: 148_400,
        updated_at: new Date().toISOString(),
      },
      metrics: {
        turn_count: 5,
        total_input_tokens: 112_000,
        total_output_tokens: 14_200,
        total_thought_tokens: 4_100,
        total_cached_read_tokens: 89_500,
        total_cached_write_tokens: 8_400,
        total_uncached_input_tokens: 22_500,
        total_tokens: 126_200,
        total_duration_ms: 110_800,
        total_generation_ms: 92_100,
        last_tps: 130.61,
        last_generation_tps: 157.64,
        avg_tps: 128.17,
        avg_generation_tps: 154.18,
        last_ttft_ms: 420,
        last_cache_hit_percent: 81.8,
        cache_hit_percent: 79.9,
      },
      subagent_count: 2,
      running_subagent_count: 1,
      has_swarm: true,
      swarm_working_count: 2,
      swarm_member_count: 4,
      agent_activity: DEMO_AGENT_ACTIVITY,
      created_at: new Date(Date.now() - 42 * 60_000).toISOString(),
      updated_at: new Date(Date.now() - 15_000).toISOString(),
    },
    {
      session_id: 'sess_mobile_02',
      project_id: 'proj_agy',
      cwd: 'C:\\Users\\dev\\workspace\\agy-mobile',
      pool: 'sandbox',
      title: 'Audit Android EcosystemSheet 404 fallback',
      status: 'idle',
      model: 'gemini-2.5-pro',
      thinking_level: 'high',
      mode: 'plan',
      context_usage: {
        used_tokens: 46_200,
        context_window_size: 524_288,
        raw_context_window_size: 1_048_576,
        usage_percent: 8.81,
        input_tokens: 38_000,
        output_tokens: 5_100,
        cached_read_tokens: 22_000,
        cached_write_tokens: 0,
        thought_tokens: 3_100,
        total_tokens: 46_200,
        updated_at: new Date(Date.now() - 3 * 3600_000).toISOString(),
      },
      subagent_count: 0,
      running_subagent_count: 0,
      has_swarm: false,
      swarm_working_count: 0,
      swarm_member_count: 0,
      created_at: new Date(Date.now() - 4 * 3600_000).toISOString(),
      updated_at: new Date(Date.now() - 3 * 3600_000).toISOString(),
    },
    {
      session_id: 'sess_cli_03',
      project_id: '',
      cwd: 'C:\\Users\\dev\\AppData\\Local\\agy-bridge\\workspace',
      pool: 'standard',
      title: 'Quick CLI check: verify agy mcp list & quota',
      status: 'idle',
      model: 'gemini-2.5-flash',
      thinking_level: 'low',
      mode: 'default',
      subagent_count: 0,
      running_subagent_count: 0,
      has_swarm: false,
      swarm_working_count: 0,
      swarm_member_count: 0,
      created_at: new Date(Date.now() - 18 * 3600_000).toISOString(),
      updated_at: new Date(Date.now() - 17 * 3600_000).toISOString(),
    },
  ],
  srv_linux_gpu: [
    {
      session_id: 'sess_gpu_01',
      project_id: 'proj_trainer',
      cwd: '/home/dev/eval-harness',
      pool: 'standard',
      title: 'Run nightly SWE-bench lite regression suite',
      status: 'running',
      model: 'gemini-2.5-pro',
      thinking_level: 'high',
      mode: 'accept-edits',
      context_usage: {
        used_tokens: 214_500,
        context_window_size: 524_288,
        raw_context_window_size: 1_048_576,
        usage_percent: 40.91,
        input_tokens: 185_000,
        output_tokens: 18_400,
        cached_read_tokens: 140_000,
        cached_write_tokens: 11_000,
        thought_tokens: 11_100,
        total_tokens: 214_500,
        updated_at: new Date().toISOString(),
      },
      subagent_count: 0,
      running_subagent_count: 0,
      has_swarm: false,
      swarm_working_count: 0,
      swarm_member_count: 0,
      created_at: new Date(Date.now() - 25 * 60_000).toISOString(),
      updated_at: new Date(Date.now() - 8_000).toISOString(),
    },
  ],
};

export const DEMO_CONFIG_OPTIONS: SessionConfigOptions = {
  config_options: [
    {
      id: 'model',
      name: 'Model',
      category: 'model',
      current_value: 'claude-sonnet-4-5',
      options: [
        { value: 'claude-sonnet-4-5', label: 'Claude Sonnet 4.5', description: 'Balanced coding & speed' },
        { value: 'gemini-2.5-pro', label: 'Gemini 2.5 Pro', description: 'Deep reasoning & long context' },
        { value: 'gemini-2.5-flash', label: 'Gemini 2.5 Flash', description: 'Ultra-fast lightweight edits' },
      ],
    },
    {
      id: 'thought_level',
      name: 'Thinking',
      category: 'thought_level',
      current_value: 'medium',
      options: [
        { value: 'off', label: 'Off', description: 'Direct response without reasoning tokens' },
        { value: 'low', label: 'Low', description: 'Light verification' },
        { value: 'medium', label: 'Medium', description: 'Balanced architectural reasoning' },
        { value: 'high', label: 'High', description: 'Deep multi-step debugging' },
      ],
    },
  ],
  modes: [
    { id: 'default', name: 'Default', description: 'Ask before running edits or shell commands' },
    { id: 'accept-edits', name: 'Accept Edits', description: 'Auto-approve workspace file edits' },
    { id: 'plan', name: 'Plan', description: 'Read-only planning before changing files' },
    { id: 'auto', name: 'Auto', description: 'Autonomous execution inside workspace' },
  ],
  current_mode_id: 'default',
};

export const DEMO_SLASH_COMMANDS: SlashCommandItem[] = [
  { name: 'compact', description: 'Compact conversation history to reclaim context window', source: 'session' },
  { name: 'plan', description: 'Switch into structured read-only planning mode', source: 'session' },
  { name: 'goal', description: 'Run an autonomous multi-step goal until verified done', source: 'session' },
  { name: 'swarm', description: 'Coordinate parallel worker agents on a shared board', source: 'session' },
  { name: 'review', description: 'Review current unstaged Git diff for defects and edge cases', source: 'session' },
  { name: 'usage', description: 'Inspect current subscription model quota windows', source: 'session' },
];

export const DEMO_PENDING_PERMISSIONS: PendingPermission[] = [
  {
    req_id: 'perm_demo_01',
    session_id: 'sess_proxy_01',
    server_id: 'local',
    tool_name: 'run_command',
    title: 'Run Go proxy verification tests',
    summary: 'Execute sysproxy WinINET & ACP pool reload tests on Windows',
    command_or_path: 'go test -v ./internal/sysproxy/... ./internal/acp/...',
    diff_preview: `--- a/agy-bridge/internal/sysproxy/sysproxy_windows.go
+++ b/agy-bridge/internal/sysproxy/sysproxy_windows.go
@@ -44,6 +44,10 @@ func ParseProxyOverride(raw string) string {
 	parts := strings.Split(raw, ";")
 	out := make([]string, 0, len(parts)+3)
+	for _, required := range []string{"localhost", "127.0.0.1", "::1"} {
+		out = appendUnique(out, required)
+	}
 	for _, p := range parts {`,
    risk_level: 'high',
    options: [
      { option_id: 'allow_once', label: 'Allow Once', kind: 'allow_once' },
      { option_id: 'allow_always', label: 'Always Allow in Workspace', kind: 'allow_always' },
      { option_id: 'reject_once', label: 'Reject', kind: 'reject_once' },
    ],
    created_at: new Date(Date.now() - 12_000).toISOString(),
  },
];

export const DEMO_QUEUED_PROMPTS: Record<string, QueuedPromptItem[]> = {
  'local::sess_proxy_01': [
    {
      queue_id: 'q_demo_1',
      session_id: 'sess_proxy_01',
      text: 'After the proxy tests pass, also verify `/api/v1/ecosystem/mcp` output parsing.',
      attachments: [],
      position: 1,
      created_at: new Date(Date.now() - 5_000).toISOString(),
    },
  ],
};

export const DEMO_EVENTS_BY_SESSION: Record<string, EventEnvelope[]> = {
  'local::sess_proxy_01': [
    {
      seq: 101,
      ts: new Date(Date.now() - 6 * 60_000).toISOString(),
      session_id: 'sess_proxy_01',
      type: 'turn.started',
      payload: {
        turn_id: 'turn_1',
        user_message:
          'Configure automatic Windows system proxy injection (`127.0.0.1:7897`) into `agy acp` so users never need TUN mode, and show a subtle proxy indicator in the desktop sidebar.',
      },
    },
    {
      seq: 102,
      ts: new Date(Date.now() - 5 * 60_000).toISOString(),
      session_id: 'sess_proxy_01',
      type: 'session.update',
      payload: {
        kind: 'thought_chunk',
        text: 'Let me inspect the WinINET registry fields (`ProxyEnable`, `ProxyServer`, `ProxyOverride`, `AutoConfigURL`) and check how `PoolManager` spawns `agy acp --process-per-session`. We should guarantee `localhost,127.0.0.1,::1` are always present in `NO_PROXY` so local bridge IPC never loops back through the proxy.',
      },
    },
    {
      seq: 103,
      ts: new Date(Date.now() - 5 * 60_000 + 2000).toISOString(),
      session_id: 'sess_proxy_01',
      type: 'session.update',
      payload: {
        kind: 'tool_call',
        tool_call_id: 'tc_1',
        tool_name: 'read_file',
        title: 'Read agy-bridge/internal/acp/manager.go',
        status: 'completed',
        input_summary: 'path: agy-bridge/internal/acp/manager.go (L1-L140)',
        output: 'Read 140 lines — PoolManager builds subprocess env in buildChildEnv().',
      },
    },
    {
      seq: 104,
      ts: new Date(Date.now() - 5 * 60_000 + 4000).toISOString(),
      session_id: 'sess_proxy_01',
      type: 'session.update',
      payload: {
        kind: 'tool_call',
        tool_call_id: 'tc_2',
        tool_name: 'edit_file',
        title: 'Update agy-bridge/internal/sysproxy/sysproxy_windows.go',
        status: 'completed',
        input_summary: 'Add WinINET Registry parser + WinHTTP PAC lookup',
        output: 'Updated 84 lines cleanly.',
      },
    },
    {
      seq: 105,
      ts: new Date(Date.now() - 5 * 60_000 + 6000).toISOString(),
      session_id: 'sess_proxy_01',
      type: 'session.update',
      payload: {
        kind: 'tool_call',
        tool_call_id: 'tc_3',
        tool_name: 'edit_file',
        title: 'Wire PoolManager.ReloadWithProxy() in server.go',
        status: 'completed',
        input_summary: 'Auto-reload idle ACP pools or mark reload_pending when active',
        output: 'Updated server.go (+42/-4).',
      },
    },
    {
      seq: 106,
      ts: new Date(Date.now() - 5 * 60_000 + 8000).toISOString(),
      session_id: 'sess_proxy_01',
      type: 'session.update',
      payload: {
        kind: 'plan',
        steps: [
          { id: 'p1', title: 'Read HKCU Internet Settings & PAC via WinHTTP', status: 'completed' },
          { id: 'p2', title: 'Inject HTTP_PROXY / HTTPS_PROXY / NO_PROXY into agy subprocesses', status: 'completed' },
          { id: 'p3', title: 'Run Windows sysproxy & ACP pool reload test suite', status: 'in_progress' },
        ],
      },
    },
    {
      seq: 107,
      ts: new Date(Date.now() - 4 * 60_000).toISOString(),
      session_id: 'sess_proxy_01',
      type: 'session.update',
      payload: {
        kind: 'message_chunk',
        text: `Implemented automatic Windows System Proxy sync (no TUN mode required):

- **WinINET & PAC**: Reads \`ProxyEnable\`, \`ProxyServer\`, and \`AutoConfigURL\` directly from Windows Registry with loopback bypass (\`localhost,127.0.0.1,::1\`).
- **Zero-Disruption Reload**: Idle ACP pools recycle immediately; active turns apply seamlessly once idle.

\`\`\`go
func BuildProxyEnv(st ProxyStatus) []string {
    if st.Mode == "direct" || !st.Enabled {
        return StripProxyKeys(os.Environ())
    }
    return WithProxyOverrides(os.Environ(), st.HTTPProxy, st.HTTPSProxy, st.NoProxy)
}
\`\`\`

Ready to run the Windows \`sysproxy\` & \`acp\` verification tests — please approve below.`,
      },
    },
    {
      seq: 108,
      ts: new Date(Date.now() - 12_000).toISOString(),
      session_id: 'sess_proxy_01',
      type: 'session.update',
      payload: {
        kind: 'tool_call',
        tool_call_id: 'tc_4',
        tool_name: 'run_command',
        title: 'go test -v ./internal/sysproxy/... ./internal/acp/...',
        status: 'running',
        input_summary: 'go test -v ./internal/sysproxy/... ./internal/acp/...',
        output: '',
      },
    },
  ],
  'local::sess_mobile_02': [
    {
      seq: 1,
      ts: new Date(Date.now() - 3 * 3600_000).toISOString(),
      session_id: 'sess_mobile_02',
      type: 'turn.started',
      payload: {
        turn_id: 't_m1',
        user_message: 'Verify that EcosystemSheet handles HTTP 404 gracefully when connected to v0.3.4 bridges.',
      },
    },
    {
      seq: 2,
      ts: new Date(Date.now() - 3 * 3600_000 + 8000).toISOString(),
      session_id: 'sess_mobile_02',
      type: 'session.update',
      payload: {
        kind: 'message_chunk',
        text: 'Confirmed: `BridgeApiException(404)` maps cleanly to the friendly **"Unsupported on older bridge"** empty state without crashing or clearing cached tabs.',
      },
    },
    {
      seq: 3,
      ts: new Date(Date.now() - 3 * 3600_000 + 9000).toISOString(),
      session_id: 'sess_mobile_02',
      type: 'turn.completed',
      payload: {
        turn_id: 't_m1',
        stop_reason: 'end_turn',
        turn_metrics: {
          duration_ms: 2450,
          ttft_ms: 420,
          generation_ms: 2030,
          input_tokens: 11250,
          output_tokens: 320,
          thought_tokens: 90,
          cached_read_tokens: 9200,
          cached_write_tokens: 1100,
          uncached_input_tokens: 2050,
          total_tokens: 11570,
          tps: 130.61,
          generation_tps: 157.64,
          cache_hit_percent: 81.8,
          cache_saved_tokens: 9200,
        },
        session_metrics: {
          turn_count: 1,
          total_input_tokens: 11250,
          total_output_tokens: 320,
          total_thought_tokens: 90,
          total_cached_read_tokens: 9200,
          total_cached_write_tokens: 1100,
          total_uncached_input_tokens: 2050,
          total_tokens: 11570,
          total_duration_ms: 2450,
          total_generation_ms: 2030,
          last_tps: 130.61,
          last_generation_tps: 157.64,
          avg_tps: 130.61,
          avg_generation_tps: 157.64,
          last_ttft_ms: 420,
          last_cache_hit_percent: 81.8,
          cache_hit_percent: 81.8,
        },
      },
    },
  ],
  'srv_linux_gpu::sess_gpu_01': [
    {
      seq: 1,
      ts: new Date(Date.now() - 20 * 60_000).toISOString(),
      session_id: 'sess_gpu_01',
      type: 'turn.started',
      payload: {
        turn_id: 't_g1',
        user_message: 'Run the nightly eval-harness regression benchmark and summarize pass rates.',
      },
    },
    {
      seq: 2,
      ts: new Date(Date.now() - 5 * 60_000).toISOString(),
      session_id: 'sess_gpu_01',
      type: 'session.update',
      payload: {
        kind: 'message_chunk',
        text: 'Running shard 3/4 on `ubuntu-gpu-01` (48/60 tasks complete, current pass rate **81.2%**)...',
      },
    },
  ],
};

export const DEMO_GIT_STATUS: GitStatusResponse = {
  branch: 'feat/windows-desktop',
  ahead: 3,
  behind: 0,
  staged: [
    {
      path: 'agy-bridge/internal/sysproxy/sysproxy_windows.go',
      status: 'A',
      staged: true,
      additions: 164,
      deletions: 0,
    },
  ],
  unstaged: [
    {
      path: 'agy-bridge/internal/acp/manager.go',
      status: 'M',
      staged: false,
      additions: 38,
      deletions: 6,
    },
    {
      path: 'agy-desktop/src/components/ChatCanvas.tsx',
      status: 'M',
      staged: false,
      additions: 52,
      deletions: 11,
    },
  ],
  untracked: [
    {
      path: 'agy-desktop/src/state/streamBatcher.ts',
      status: '?',
      staged: false,
      additions: 74,
      deletions: 0,
    },
  ],
  total_additions: 328,
  total_deletions: 17,
};

export const DEMO_UNIFIED_DIFF = `diff --git a/agy-bridge/internal/sysproxy/sysproxy_windows.go b/agy-bridge/internal/sysproxy/sysproxy_windows.go
new file mode 100644
--- /dev/null
+++ b/agy-bridge/internal/sysproxy/sysproxy_windows.go
@@ -0,0 +1,24 @@
+package sysproxy
+
+import (
+	"strings"
+)
+
+// ParseProxyOverride converts Windows semicolon-delimited ProxyOverride rules
+// into a standard comma-delimited NO_PROXY string, guaranteeing loopback safety.
+func ParseProxyOverride(raw string) string {
+	out := []string{"localhost", "127.0.0.1", "::1"}
+	seen := map[string]bool{"localhost": true, "127.0.0.1": true, "::1": true}
+	for _, part := range strings.Split(raw, ";") {
+		item := strings.TrimSpace(part)
+		if item == "" || strings.EqualFold(item, "<local>") {
+			continue
+		}
+		if !seen[item] {
+			seen[item] = true
+			out = append(out, item)
+		}
+	}
+	return strings.Join(out, ",")
+}
diff --git a/agy-bridge/internal/acp/manager.go b/agy-bridge/internal/acp/manager.go
--- a/agy-bridge/internal/acp/manager.go
+++ b/agy-bridge/internal/acp/manager.go
@@ -88,7 +88,12 @@ func (m *PoolManager) SetProxyEnv(env []string) {
 func (m *PoolManager) buildChildEnv() []string {
 	base := os.Environ()
-	return append(base, m.extraEnv...)
+	merged := applyProxyOverrides(base, m.proxyEnv)
+	if m.disableTelemetry {
+		merged = append(merged, "AGY_DISABLE_TELEMETRY=1")
+	}
+	return append(merged, m.extraEnv...)
 }
`;

export const DEMO_TREE_BY_PATH: Record<string, FileTreeEntry[]> = {
  '': [
    { name: 'agy-bridge', path: 'agy-bridge', is_dir: true, size: 0, modified_at: '2026-12-01T14:00:00Z' },
    { name: 'agy-desktop', path: 'agy-desktop', is_dir: true, size: 0, modified_at: '2026-12-01T14:15:00Z' },
    { name: 'agy-mobile', path: 'agy-mobile', is_dir: true, size: 0, modified_at: '2026-12-01T13:40:00Z' },
    { name: 'docs', path: 'docs', is_dir: true, size: 0, modified_at: '2026-12-01T12:00:00Z' },
    { name: 'DESIGN_SPEC.md', path: 'DESIGN_SPEC.md', is_dir: false, size: 35986, modified_at: '2026-12-01T12:00:00Z' },
    { name: 'README.md', path: 'README.md', is_dir: false, size: 8095, modified_at: '2026-12-01T12:00:00Z' },
  ],
  'agy-bridge': [
    { name: 'cmd', path: 'agy-bridge/cmd', is_dir: true, size: 0, modified_at: '2026-12-01T14:00:00Z' },
    { name: 'internal', path: 'agy-bridge/internal', is_dir: true, size: 0, modified_at: '2026-12-01T14:05:00Z' },
    { name: 'go.mod', path: 'agy-bridge/go.mod', is_dir: false, size: 1240, modified_at: '2026-12-01T14:00:00Z' },
  ],
  'agy-bridge/internal': [
    { name: 'sysproxy', path: 'agy-bridge/internal/sysproxy', is_dir: true, size: 0, modified_at: '2026-12-01T14:05:00Z' },
    { name: 'acp', path: 'agy-bridge/internal/acp', is_dir: true, size: 0, modified_at: '2026-12-01T14:05:00Z' },
    { name: 'server', path: 'agy-bridge/internal/server', is_dir: true, size: 0, modified_at: '2026-12-01T14:05:00Z' },
  ],
  'agy-bridge/internal/sysproxy': [
    {
      name: 'sysproxy_windows.go',
      path: 'agy-bridge/internal/sysproxy/sysproxy_windows.go',
      is_dir: false,
      size: 4820,
      modified_at: '2026-12-01T14:05:00Z',
    },
  ],
  'agy-desktop': [
    { name: 'src', path: 'agy-desktop/src', is_dir: true, size: 0, modified_at: '2026-12-01T14:15:00Z' },
    { name: 'package.json', path: 'agy-desktop/package.json', is_dir: false, size: 960, modified_at: '2026-12-01T14:00:00Z' },
  ],
  'agy-desktop/src': [
    { name: 'App.tsx', path: 'agy-desktop/src/App.tsx', is_dir: false, size: 4210, modified_at: '2026-12-01T14:15:00Z' },
    { name: 'state/streamBatcher.ts', path: 'agy-desktop/src/state/streamBatcher.ts', is_dir: false, size: 1920, modified_at: '2026-12-01T14:10:00Z' },
  ],
};

export const DEMO_FILES_BY_PATH: Record<string, FileContentResponse> = {
  'README.md': {
    project_id: 'proj_agy',
    path: 'README.md',
    language: 'markdown',
    is_binary: false,
    truncated: false,
    size: 8095,
    message: '',
    content: `# Antigravity Desktop & Mobile Bridge

Local-first, ToS-compliant Windows Desktop & Android companion powered by official \`agy acp\`.

- **Zero TUN Mode**: Automatically syncs Windows WinINET / PAC proxy settings into \`agy\` subprocesses.
- **Multi-Machine Control**: Manage This PC alongside Linux/macOS remote bridges over Tailscale or LAN.
- **Strict Compliance**: Never touches \`~/.gemini\`; authenticates exclusively via official \`agy acp --login\`.`,
  },
  'agy-bridge/internal/sysproxy/sysproxy_windows.go': {
    project_id: 'proj_agy',
    path: 'agy-bridge/internal/sysproxy/sysproxy_windows.go',
    language: 'go',
    is_binary: false,
    truncated: false,
    size: 4820,
    message: '',
    content: `package sysproxy

import "strings"

// ParseProxyOverride converts Windows semicolon-delimited ProxyOverride rules
// into a standard comma-delimited NO_PROXY string, guaranteeing loopback safety.
func ParseProxyOverride(raw string) string {
	out := []string{"localhost", "127.0.0.1", "::1"}
	seen := map[string]bool{"localhost": true, "127.0.0.1": true, "::1": true}
	for _, part := range strings.Split(raw, ";") {
		item := strings.TrimSpace(part)
		if item == "" || strings.EqualFold(item, "<local>") {
			continue
		}
		if !seen[item] {
			seen[item] = true
			out = append(out, item)
		}
	}
	return strings.Join(out, ",")
}`,
  },
};

export const DEMO_GIT_LOG: GitLogEntry[] = [
  {
    hash: '9e8c3a1f2d74b08123',
    short_hash: '9e8c3a1',
    author: 'Developer',
    date: '14m ago',
    message: 'feat(sysproxy): auto-inject Windows WinINET & PAC proxy into agy pools',
  },
  {
    hash: '4b71a2d88f10e93211',
    short_hash: '4b71a2d',
    author: 'Developer',
    date: '1h ago',
    message: 'feat(desktop): add Tauri v2 DPAPI vault and ConPTY interactive terminal',
  },
  {
    hash: 'c32d90e7a14f6c0921',
    short_hash: 'c32d90e',
    author: 'Developer',
    date: '3h ago',
    message: 'feat(ecosystem): expose official agy mcp/plugin/agents REST endpoints',
  },
];

export const DEMO_QUOTA: QuotaSnapshot = {
  available: true,
  unavailable_reason: '',
  tier: {
    name: 'Google AI Ultra',
    id: 'ai_ultra',
    upgrade_uri: 'https://antigravity.google',
  },
  description: 'Official Antigravity CLI subscription quota',
  groups: [
    {
      name: 'Gemini Models',
      description: 'Gemini 2.5 Pro & Flash',
      buckets: [
        {
          id: 'gem_5h',
          name: '5-hour rolling window',
          description: '',
          window: '5h',
          remaining_fraction: 0.84,
          remaining_percent: 84,
          reset_time: new Date(Date.now() + 3.2 * 3600_000).toISOString(),
        },
        {
          id: 'gem_7d',
          name: 'Weekly quota',
          description: '',
          window: '7d',
          remaining_fraction: 0.72,
          remaining_percent: 72,
          reset_time: new Date(Date.now() + 4.5 * 86400_000).toISOString(),
        },
      ],
    },
    {
      name: 'Claude & Partner Models',
      description: 'Claude Sonnet 4.5 & Opus',
      buckets: [
        {
          id: 'cld_5h',
          name: '5-hour rolling window',
          description: '',
          window: '5h',
          remaining_fraction: 0.61,
          remaining_percent: 61,
          reset_time: new Date(Date.now() + 2.4 * 3600_000).toISOString(),
        },
        {
          id: 'cld_7d',
          name: 'Weekly quota',
          description: '',
          window: '7d',
          remaining_fraction: 0.54,
          remaining_percent: 54,
          reset_time: new Date(Date.now() + 3.8 * 86400_000).toISOString(),
        },
      ],
    },
  ],
  credits: {
    available: true,
    remaining_credits: 1840,
  },
  fetched_at: new Date().toISOString(),
};

export const DEMO_MCP_SERVERS: McpServerItem[] = [
  {
    name: 'github',
    transport: 'stdio',
    command_or_url: 'npx -y @modelcontextprotocol/server-github',
    enabled: true,
    status: 'connected',
    raw_line: 'github (stdio) - enabled',
  },
  {
    name: 'postgres-readonly',
    transport: 'http',
    command_or_url: 'http://127.0.0.1:4120/mcp',
    enabled: true,
    status: 'connected',
    raw_line: 'postgres-readonly (http) - enabled',
  },
  {
    name: 'figma-dev',
    transport: 'sse',
    command_or_url: 'https://mcp.figma.com/sse',
    enabled: false,
    status: 'disabled',
    raw_line: 'figma-dev (sse) - disabled',
  },
];

export const DEMO_PLUGINS: PluginItem[] = [
  {
    name: 'chrome-devtools-plugin',
    version: '1.4.2',
    description: 'Reliable automation, in-depth debugging, and performance analysis in Chrome.',
    enabled: true,
    marketplace: 'antigravity-plugins-official',
    source: 'official',
  },
  {
    name: 'cloudflare',
    version: '0.9.1',
    description: 'Build, deploy, and inspect Workers, KV, D1, and R2 via MCP.',
    enabled: true,
    marketplace: 'antigravity-plugins-partners',
    source: 'partner',
  },
  {
    name: 'figma',
    version: '1.1.0',
    description: 'Inspect Figma frames and Code Connect mappings.',
    enabled: false,
    marketplace: 'antigravity-plugins-partners',
    source: 'partner',
  },
];

export const DEMO_AGENTS: AgentItem[] = [
  { name: 'generalist', description: 'Balanced engineering agent for code edits and testing', source: 'builtin' },
  { name: 'verifier', description: 'Independent verification & ToS compliance auditor', source: 'builtin' },
  { name: 'explorer', description: 'Fast read-only repository search & architecture mapper', source: 'builtin' },
];
