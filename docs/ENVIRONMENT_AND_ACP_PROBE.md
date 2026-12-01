# Phase 0: Host Environment Audit & Live `agy acp` Wire-Protocol Probe

> **Probe Date**: 2026-12-01 (UTC) / 2026-12-02 (CST)  
> **Scope**: Ubuntu host preflight check + live stdio NDJSON JSON-RPC 2.0 wire-protocol capture against the unmodified official `agy acp` binary.  
> **ToS Compliance**: Strictly executed against unmodified `agy acp` over stdio JSON-RPC 2.0 with authentic `clientInfo: {"name":"agy-mobile-bridge","version":"1.0.0"}` and `clientCapabilities: {}`. Zero files under `~/.gemini/` were read, inspected, or modified.

---

## 1. Host Toolchain & Environment Audit

### 1.1 Summary Matrix

| Category | Item | Observed Status on Host | Notes / Impact |
| :--- | :--- | :--- | :--- |
| **OS & Arch** | Distribution | **Ubuntu 22.04.5 LTS (Jammy Jellyfish)** | `DESIGN_SPEC.md` targets Ubuntu 24.04 LTS; Go static binary + `systemd --user` work identically on 22.04 and 24.04. |
| | Kernel / Arch | `Linux 5.15.0-203-generic` / **`x86_64` (`linux/amd64`)** | Build host target is `linux/amd64` (cross-compile `linux/arm64` via `GOARCH=arm64`). |
| **Go & Git** | Go | **`go1.23.1 linux/amd64`** (`/usr/local/bin/go`) | Meets Go 1.23+ requirement (`GOPROXY=https://proxy.golang.org,direct`). |
| | Git | **`git 2.34.1`** (`/usr/bin/git`) | Ready for `fsgit` (`git status` / `git diff` / `git log`). |
| **Antigravity CLI** | `agy` Binary | **Installed (`1.5.14`)** at `$HOME/.local/bin/agy` | **IMPORTANT**: NOT in default non-login / `systemd --user` `PATH`! Only present in interactive login `PATH`. Config & `install.sh` MUST resolve and persist an explicit absolute `agy.binary_path`. |
| | `agy acp` Auth | **Authenticated** (active session) | `session/list`, `session/new`, `session/prompt`, `session/close` all succeeded without `-32000`. |
| | `--sandbox` Flag | **Supported & Verified** | Both `initialize` and `session/new` + `session/close` succeeded cleanly on this host. |
| **Network / VPN** | Tailscale | **Not installed / Not active** | `tailscale` binary absent; no `tailscale0` interface. |
| | WireGuard | **Not installed** | `wg` / `wg-quick` absent. |
| | IPv4 Interfaces | `lo` (`127.0.0.1/8`), `eth0` (`10.0.78.7/24`), Docker bridges (`172.17-25.0.1/16`) | `agy-bridge pair` / `doctor` / `install.sh` MUST handle missing Tailscale gracefully (never auto-bind `0.0.0.0`; allow explicit private/loopback bind such as `127.0.0.1:8787` or LAN IP with warning). |
| **Service Daemon** | `systemctl --user` | **Running** (`State: running`, 0 failed units) | Ready for user-level `agy-bridge.service`. |
| | `loginctl` Linger | **`Linger=yes`** (UID 1000) | User systemd services already persist after logout. |
| **Android Build** | Java / JDK | **Not installed** (`java` / `javac` missing, `JAVA_HOME` unset) | Cannot run Gradle or JVM unit tests on this host until JDK 17+ is installed. |
| | Android SDK | **Not installed** (`ANDROID_HOME` / `ANDROID_SDK_ROOT` unset; `/opt/android*`, `~/Android`, `/usr/lib/android-sdk` absent) | Cannot assemble debug/release APK on this host without installing JDK + Android command-line SDK tools. |
| | Gradle / ADB / Kotlin | **Not installed** (`gradle`, `sdkmanager`, `adb`, `kotlinc` absent) | Android project must include Gradle Wrapper (`gradlew` + `gradle/wrapper/gradle-wrapper.properties`) for portable CI/dev builds. |
| **Auxiliary CLI** | Utilities | `python3 3.10.12`, `curl`, `jq` | Useful for integration scripts and diagnostics. |
| **Network Access** | Go Proxy | **Reachable (`HTTP 200`, ~0.13s)** | `https://proxy.golang.org/gopkg.in/yaml.v3/@v/list` |
| | Maven Central | **Reachable (`HTTP 200`, ~0.13s)** | `https://repo1.maven.org/maven2/` |
| | Google Android Maven | **Reachable (`HTTP 200`, ~0.18s)** | `https://dl.google.com/dl/android/maven2/master-index.xml` |
| | Gradle Distributions | **Reachable (`HTTP 200`, ~0.33s)** | `https://services.gradle.org/distributions/` |

### 1.2 `agy` Path & Packaging Details

- **Version**: `1.5.14` (newer than `1.5.3` documented in `DESIGN_SPEC.md` Section 3.2).
- **Binary location**: `$HOME/.local/bin/agy` (single standalone executable, ~273 MB; note `$HOME/.local/bin/agy` and `/www/<user>/.local/bin/agy` share the same inode on this host).
- **PATH discrepancy (critical for `systemd --user` and non-login shells)**:
  - Non-login `PATH` omits `$HOME/.local/bin`, so `exec.LookPath("agy")` fails under default `systemd --user` environments.
  - **Recommendation**: `agy-bridge` (`config`, `doctor`, `install.sh`) should search `agy.binary_path` from YAML first, then `exec.LookPath("agy")`, then common fallback paths (`~/.local/bin/agy`, `/usr/local/bin/agy`) when generating config or running diagnostics.

### 1.3 `agy acp --help` Output (v1.5.14)

```text
Usage: agy acp [flags]

Start the Agent Client Protocol (ACP) stdio server

Flags:
  --add-dir                         Add a directory to the workspace (repeatable) (default [])
  --agent                           Agent for the ACP session
  --app-data-dir                    Path where application data is stored (default antigravity-cli)
  --app_data_dir                    Path where application data is stored (default antigravity-cli)
  --cli_dir_name                    Subdirectory under app_data_dir for CLI settings and logs
  --cli_log_file                    Override ACP log file path
  --cloud_code_endpoint             CCPA API URL (default https://daily-cloudcode-pa.googleapis.com)
  --dangerously-skip-permissions    Auto-approve all tool permission requests
  --disable-telemetry               If true, disable telemetry
  --disable_telemetry               If true, disable telemetry
  --gemini-dir                      Path where Gemini files are stored (default .gemini)
  --gemini_dir                      Path where Gemini files are stored (default .gemini)
  -h                                Show help
  --help                            Show help
  --ide-mcp-port                    Port for host IDE tools MCP server (requires 'nc' in $PATH) (default 0)
  --ide_mcp_port                    Port for host IDE tools MCP server (requires 'nc' in $PATH) (default 0)
  --include-default-customizations  Include default customizations (default true)
  --is_google3_workspace            Whether running in Google environment
  --is_google_internal              Deprecated: use is_google3_workspace
  --log-file                        Override ACP log file path
  --login                           Log in with Google interactively, then exit (ACP terminal auth)
  --override_user_agent_name        Override user agent name for HTTP requests
  --process-per-session             Serve each session from an isolated worker process
  --sandbox                         Run in a sandbox with terminal restrictions enabled
  --stdio                           Use stdio JSON-RPC transport (default)
  --use_stubby_auth                 Use LOAS auth
  --worker                          Serve a single session for an ACP front process (internal)
```

---

## 2. Live `agy acp` Wire-Protocol Probe (NDJSON JSON-RPC 2.0)

### 2.1 Probe Execution Conditions

- **Command (Standard Pool)**: `timeout -k 5 45 $HOME/.local/bin/agy acp --process-per-session`
- **Command (Sandbox Pool)**: `timeout -k 5 35 $HOME/.local/bin/agy acp --process-per-session --sandbox`
- **Temporary Workspace**: `/tmp/agy-probe-test` (created empty before probe and deleted immediately after; verified `exists=False`).
- **Transport**: Line-delimited JSON (NDJSON) over stdin/stdout; stderr read asynchronously on a separate thread.
- **Observed stderr / noise**: `0` lines on stderr, `0` non-JSON lines on stdout, exit code `0` in all runs.

---

### 2.2 `initialize`

**Request (Bridge -> `agy acp`)**:
```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "initialize",
  "params": {
    "protocolVersion": 1,
    "clientInfo": {
      "name": "agy-mobile-bridge",
      "version": "1.0.0"
    },
    "clientCapabilities": {}
  }
}
```

**Response (`agy acp` -> Bridge, ~0.35s–0.88s)**:
```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "result": {
    "protocolVersion": 1,
    "agentCapabilities": {
      "loadSession": true,
      "load_session": true,
      "promptCapabilities": {
        "image": true,
        "audio": false,
        "embeddedContext": true
      },
      "sessionCapabilities": {
        "resume": {},
        "close": {},
        "load": {},
        "list": {},
        "additionalDirectories": {}
      },
      "session_capabilities": {
        "resume": {},
        "close": {},
        "load": {},
        "list": {},
        "additionalDirectories": {}
      },
      "mcpCapabilities": {
        "http": true
      },
      "mcp_capabilities": {
        "http": true
      },
      "auth": {
        "logout": {}
      },
      "_meta": {
        "antigravity": {
          "tier": true,
          "systemPrompt": {
            "append": true
          }
        }
      }
    },
    "agentInfo": {
      "name": "Antigravity ACP Server",
      "version": "1.5.14"
    },
    "authMethods": [
      {
        "id": "oauth-personal",
        "name": "Log in with Google",
        "description": "Log in with your Google account"
      },
      {
        "id": "oauth-business",
        "name": "Log in with Gemini Enterprise",
        "description": "Log in with your Gemini Enterprise account"
      },
      {
        "id": "gemini-api-key",
        "name": "Gemini API key",
        "description": "Use an API key with Gemini Developer API"
      },
      {
        "id": "agent-platform",
        "name": "Gemini Enterprise Agent Platform",
        "description": "Use Gemini Enterprise Agent Platform (formerly Vertex AI) with Application Default Credentials"
      }
    ]
  }
}
```

**Notes**:
- `agentCapabilities` emits BOTH camelCase and snake_case aliases (`loadSession`/`load_session`, `sessionCapabilities`/`session_capabilities`, `mcpCapabilities`/`mcp_capabilities`).
- `authMethods` is always populated in `initialize` even when already authenticated; actual auth validity is confirmed by `session/list` or `session/new` (unauthenticated sessions return JSON-RPC error code `-32000`).

---

### 2.3 `session/list`

**Request (Bridge -> `agy acp`)**:
```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "method": "session/list",
  "params": {}
}
```

**Response (`agy acp` -> Bridge, ~4.19s for ~34 historical sessions; paths/titles redacted)**:
```json
{
  "jsonrpc": "2.0",
  "id": 2,
  "result": {
    "sessions": [
      {
        "sessionId": "<uuid-1>",
        "cwd": "/path/to/whitelisted-project",
        "title": "Example Active Session Title",
        "updatedAt": "2026-12-01T16:06:18Z"
      },
      {
        "sessionId": "<uuid-2>",
        "cwd": "/path/to/another-project",
        "title": "Older Session With Zero Timestamp",
        "updatedAt": "0001-01-01T00:00:00Z"
      }
    ]
  }
}
```

**Implementation Caveats**:
1. **Latency**: Cold `session/list` took **4.19s** on this host. Use a generous RPC timeout (e.g., `20s–30s`) rather than a tight `2s` timeout.
2. **Zero timestamps**: Legacy sessions can return Go's zero time `"0001-01-01T00:00:00Z"` in `updatedAt`. Bridge and Android MUST parse/sort this safely (treat `<= 1970-01-01` as missing/oldest rather than crashing date formatters).
3. **Whitelist filtering**: `session/list` returns sessions across ALL directories ever opened by the user on the machine. Bridge MUST filter or map `cwd` against the configured `projects` whitelist so non-whitelisted directories are never exposed via file/Git endpoints.

---

### 2.4 `session/new`

**Request (Bridge -> `agy acp`)**:
```json
{
  "jsonrpc": "2.0",
  "id": 3,
  "method": "session/new",
  "params": {
    "cwd": "/tmp/agy-probe-test",
    "mcpServers": []
  }
}
```

**Response (`agy acp` -> Bridge, ~1.76s–3.12s; `_meta.antigravity.tier` generalized)**:
```json
{
  "jsonrpc": "2.0",
  "id": 3,
  "result": {
    "sessionId": "15162902-ef06-4493-9ae3-376d005ce6f9",
    "models": {
      "currentModelId": "gemini-4-neon-high",
      "availableModels": [
        { "modelId": "gemini-4-neon-high", "name": "Gemini 4 Neon (High)" },
        { "modelId": "gemini-4-neon-xhigh", "name": "Gemini 4 Neon (XHigh)" },
        { "modelId": "gemini-4-neon-medium", "name": "Gemini 4 Neon (Medium)" },
        { "modelId": "gemini-4-neon-low", "name": "Gemini 4 Neon (Low)" },
        { "modelId": "gemini-4-carbon-medium", "name": "Gemini 4 Carbon (Medium)" },
        { "modelId": "gemini-4-carbon-high", "name": "Gemini 4 Carbon (High)" },
        { "modelId": "gemini-4-carbon-low", "name": "Gemini 4 Carbon (Low)" },
        { "modelId": "gemini-4-hydrogen-high", "name": "Gemini 4 Hydrogen (High)" },
        { "modelId": "gemini-4-hydrogen-xhigh", "name": "Gemini 4 Hydrogen (XHigh)" },
        { "modelId": "gemini-4-hydrogen-medium", "name": "Gemini 4 Hydrogen (Medium)" },
        { "modelId": "gemini-4-hydrogen-low", "name": "Gemini 4 Hydrogen (Low)" },
        { "modelId": "gemini-pro-orchestrator-neon", "name": "Orchestrator (Neon)" },
        { "modelId": "gemini-pro-orchestrator", "name": "Orchestrator (Carbon)" },
        { "modelId": "gemini-pro-orchestrator-argon", "name": "Orchestrator (Argon)" },
        { "modelId": "claude-opus-5-5-low", "name": "Claude Opus 5.5 (Low)" },
        { "modelId": "claude-opus-5-5-medium", "name": "Claude Opus 5.5 (Medium)" },
        { "modelId": "claude-opus-5-5-high", "name": "Claude Opus 5.5 (High)" },
        { "modelId": "claude-sonnet-5-5-low", "name": "Claude Sonnet 5.5 (Low)" },
        { "modelId": "claude-sonnet-5-5-medium", "name": "Claude Sonnet 5.5 (Medium)" },
        { "modelId": "claude-sonnet-5-5-high", "name": "Claude Sonnet 5.5 (High)" }
      ]
    },
    "modes": {
      "currentModeId": "default",
      "availableModes": [
        {
          "id": "default",
          "name": "Default",
          "description": "Ask before edits and commands, per your permission settings."
        },
        {
          "id": "accept-edits",
          "name": "Accept edits",
          "description": "Approve file edits in the workspace without asking."
        },
        {
          "id": "auto",
          "name": "Auto",
          "description": "Approve edits and safe commands; ask before irreversible actions."
        },
        {
          "id": "plan",
          "name": "Plan",
          "description": "Plan carefully before executing a task."
        }
      ]
    },
    "configOptions": [
      {
        "id": "model",
        "name": "Model",
        "category": "model",
        "type": "select",
        "currentValue": "gemini-4-neon",
        "options": [
          { "value": "gemini-4-neon", "name": "Gemini 4 Neon" },
          { "value": "gemini-4-carbon", "name": "Gemini 4 Carbon" },
          { "value": "gemini-4-hydrogen", "name": "Gemini 4 Hydrogen" },
          { "value": "gemini-pro-orchestrator-neon", "name": "Orchestrator (Neon)" },
          { "value": "gemini-pro-orchestrator", "name": "Orchestrator (Carbon)" },
          { "value": "gemini-pro-orchestrator-argon", "name": "Orchestrator (Argon)" },
          { "value": "claude-opus-5-5", "name": "Claude Opus 5.5" },
          { "value": "claude-sonnet-5-5", "name": "Claude Sonnet 5.5" }
        ]
      },
      {
        "id": "thought_level",
        "name": "Thinking Level",
        "category": "thought_level",
        "type": "select",
        "currentValue": "high",
        "options": [
          { "value": "low", "name": "Low" },
          { "value": "medium", "name": "Medium" },
          { "value": "high", "name": "High" },
          { "value": "xhigh", "name": "Extra" }
        ]
      },
      {
        "id": "mode",
        "name": "Mode",
        "category": "mode",
        "type": "select",
        "currentValue": "default",
        "options": [
          {
            "value": "default",
            "name": "Default",
            "description": "Ask before edits and commands, per your permission settings."
          },
          {
            "value": "accept-edits",
            "name": "Accept edits",
            "description": "Approve file edits in the workspace without asking."
          },
          {
            "value": "auto",
            "name": "Auto",
            "description": "Approve edits and safe commands; ask before irreversible actions."
          },
          {
            "value": "plan",
            "name": "Plan",
            "description": "Plan carefully before executing a task."
          }
        ]
      }
    ],
    "_meta": {
      "antigravity": {
        "tier": {
          "name": "<plan-tier-name>",
          "id": "<plan-tier-id>",
          "upgradeUri": ""
        }
      }
    }
  }
}
```

**Critical Schema Findings**:
1. **`configOptions` ID for Thinking Level is `"thought_level"`** (NOT `"thinking_level"`!).
   - Bridge REST endpoint `PATCH /api/v1/sessions/{id}/config` accepts `{ "model", "thinking_level", "mode" }` per `DESIGN_SPEC.md` Section 4.2, so Bridge MUST map REST `thinking_level` -> ACP `configId: "thought_level"` (or dynamically match by `category == "thought_level"` / `id == "thought_level"`).
2. **`models` vs `configOptions[id="model"]`**:
   - `models.availableModels` lists combined `model+thinking` IDs (e.g., `gemini-4-neon-high`), whereas `configOptions` cleanly separates `id: "model"` (e.g., `gemini-4-neon`) and `id: "thought_level"` (e.g., `low`, `medium`, `high`, `xhigh`).
   - Prefer `configOptions` as the primary UI/API source of truth so users pick Model, Thinking Level, and Mode independently—and always re-read the updated `configOptions` after changing `model` because valid `thought_level` values depend on the selected model!
3. **Four modes exist**: `default`, `accept-edits`, `auto`, `plan` (do not hardcode only 3 modes in Bridge or Android).

---

### 2.5 `session/set_config_option` & `session/set_mode`

#### `session/set_config_option`
**Request**:
```json
{
  "jsonrpc": "2.0",
  "id": 3,
  "method": "session/set_config_option",
  "params": {
    "sessionId": "<session-uuid>",
    "configId": "thought_level",
    "value": "low"
  }
}
```

**Response (<10ms)**:
Returns the full refreshed `configOptions` array:
```json
{
  "jsonrpc": "2.0",
  "id": 3,
  "result": {
    "configOptions": [
      { "id": "model", "name": "Model", "category": "model", "type": "select", "currentValue": "gemini-4-neon", "options": [ "..." ] },
      { "id": "thought_level", "name": "Thinking Level", "category": "thought_level", "type": "select", "currentValue": "low", "options": [ "..." ] },
      { "id": "mode", "name": "Mode", "category": "mode", "type": "select", "currentValue": "default", "options": [ "..." ] }
    ]
  }
}
```
Also emits an asynchronous `session/update` notification with `update.sessionUpdate == "config_option_update"`.

#### `session/set_mode`
**Request**:
```json
{
  "jsonrpc": "2.0",
  "id": 4,
  "method": "session/set_mode",
  "params": {
    "sessionId": "<session-uuid>",
    "modeId": "plan"
  }
}
```

**Response (<10ms)**:
```json
{
  "jsonrpc": "2.0",
  "id": 4,
  "result": {}
}
```
Also emits BOTH asynchronous `session/update` notifications:
1. `{"sessionUpdate": "current_mode_update", "currentModeId": "plan"}`
2. `{"sessionUpdate": "config_option_update", "configOptions": [ ... mode.currentValue = "plan" ... ]}`

*(Because `"mode"` is also present in `configOptions`, Bridge can update `model`, `thought_level`, and `mode` uniformly via `session/set_config_option`, or use `session/set_mode` specifically for mode changes.)*

---

### 2.6 `session/prompt`, `session/update` Notifications, & `session/close`

#### `session/prompt` Request
```json
{
  "jsonrpc": "2.0",
  "id": 4,
  "method": "session/prompt",
  "params": {
    "sessionId": "15162902-ef06-4493-9ae3-376d005ce6f9",
    "prompt": [
      {
        "type": "text",
        "text": "Reply with ONLY the word OK. Do not run tools."
      }
    ]
  }
}
```

#### Observed `session/update` Notification Payloads (in exact arrival order)

All notifications share the envelope:
```json
{
  "jsonrpc": "2.0",
  "method": "session/update",
  "params": {
    "sessionId": "<session-uuid>",
    "update": {
      "sessionUpdate": "<discriminator>",
      "...": "..."
    }
  }
}
```

1. **`available_commands_update`** (emitted shortly after `session/new` / first prompt; custom user skills omitted below):
```json
{
  "jsonrpc": "2.0",
  "method": "session/update",
  "params": {
    "sessionId": "15162902-ef06-4493-9ae3-376d005ce6f9",
    "update": {
      "sessionUpdate": "available_commands_update",
      "availableCommands": [
        { "name": "goal", "description": "Run until the specified goal is completely finished." },
        { "name": "compact", "description": "Compact the conversation now (summarize history to free up the context window)." },
        { "name": "plan", "description": "Plan carefully before executing a task." }
      ]
    }
  }
}
```
2. **`usage_update`** (context window usage in tokens, emitted at turn start and completion):
```json
{
  "jsonrpc": "2.0",
  "method": "session/update",
  "params": {
    "sessionId": "15162902-ef06-4493-9ae3-376d005ce6f9",
    "update": {
      "sessionUpdate": "usage_update",
      "used": 11283,
      "size": 1048576
    }
  }
}
```
3. **`session_info_update`** (auto-generated session title on first turn):
```json
{
  "jsonrpc": "2.0",
  "method": "session/update",
  "params": {
    "sessionId": "15162902-ef06-4493-9ae3-376d005ce6f9",
    "update": {
      "sessionUpdate": "session_info_update",
      "title": "Acknowledgment And Response Test"
    }
  }
}
```
4. **`agent_message_chunk`** (streaming text chunk):
```json
{
  "jsonrpc": "2.0",
  "method": "session/update",
  "params": {
    "sessionId": "15162902-ef06-4493-9ae3-376d005ce6f9",
    "update": {
      "sessionUpdate": "agent_message_chunk",
      "content": {
        "type": "text",
        "text": "OK"
      }
    }
  }
}
```
5. **`config_option_update`** & **`current_mode_update`** (observed during config/mode changes):
```json
{
  "jsonrpc": "2.0",
  "method": "session/update",
  "params": {
    "sessionId": "<session-uuid>",
    "update": {
      "sessionUpdate": "current_mode_update",
      "currentModeId": "plan"
    }
  }
}
```
```json
{
  "jsonrpc": "2.0",
  "method": "session/update",
  "params": {
    "sessionId": "<session-uuid>",
    "update": {
      "sessionUpdate": "config_option_update",
      "configOptions": [ "..." ]
    }
  }
}
```

#### Final `session/prompt` Response (~6.20s total turn latency)
```json
{
  "jsonrpc": "2.0",
  "id": 4,
  "result": {
    "stopReason": "end_turn",
    "usage": {
      "inputTokens": 11250,
      "outputTokens": 33,
      "cachedReadTokens": 0,
      "cachedWriteTokens": 0,
      "thoughtTokens": 31,
      "totalTokens": 11283
    }
  }
}
```

#### `session/close` Request & Response (~10ms)
```json
{
  "jsonrpc": "2.0",
  "id": 5,
  "method": "session/close",
  "params": {
    "sessionId": "15162902-ef06-4493-9ae3-376d005ce6f9"
  }
}
```
```json
{
  "jsonrpc": "2.0",
  "id": 5,
  "result": {}
}
```

---

### 2.7 `--sandbox` Pool Verification

Probed `agy acp --process-per-session --sandbox` end-to-end:
- `initialize`: succeeded in **0.32s**, identical `agentCapabilities` / `agentInfo` (`Antigravity ACP Server v1.5.14`).
- `session/new` (`cwd: "/tmp/agy-probe-test"`): succeeded in **1.78s**, returned valid `sessionId`, `models`, `modes`, and `configOptions`.
- `session/close`: succeeded in **<10ms** (`result: {}`).
- `stderr`: 0 lines; exit code `0`.

Conclusion: The dual-pool architecture (`standard` + lazy `sandbox` pool) from `DESIGN_SPEC.md` Section 3.2 works cleanly out of the box on this Ubuntu host.

---

## 3. Implementation Takeaways for Swarm Teams

### For `@bridge-core` & `@bridge-sec` (`agy-bridge`)
1. **Exact ACP Field Names**:
   - Notification discriminator is `params.update.sessionUpdate` (camelCase).
   - `agent_message_chunk` (and `agent_thought_chunk`) carry text under `update.content.text` (`content: {"type": "text", "text": "..."}`).
   - Thinking level config ID in ACP is **`thought_level`**, while REST `PATCH /api/v1/sessions/{id}/config` uses `thinking_level`. Bridge MUST translate `thinking_level <-> thought_level` and return the live `configOptions` dynamically rather than hardcoding options.
   - Handle additional live `session/update` types cleanly without failing deserialization: `session_info_update` (update `sessions.title` in SQLite!), `usage_update`, `available_commands_update` (can be ~6 KB, safe to ignore or pass lightly without flooding SQLite/WS).
   - Support all 4 modes returned by `agy`: `default`, `accept-edits`, `auto`, `plan`.
2. **Scanner Buffer Size**:
   - `session/list` and `available_commands_update` NDJSON lines easily exceed 10–30 KB (and large tool outputs or diffs can exceed `bufio.Scanner`'s default 64 KB limit!). Use `bufio.Reader.ReadBytes('\n')` or configure `bufio.Scanner` with a large max token size (e.g., 16 MB).
3. **Timeouts & Latency**:
   - Cold `session/list` took ~4.2s and `session/new` ~2–3s; use >= 20–30s timeouts for control RPCs, NO auto-timeout for `session/request_permission`, and long/cancel-driven context for `session/prompt`.
4. **Host Environment Compatibility**:
   - `agy` lives at `$HOME/.local/bin/agy`, which is NOT in default `systemd --user` `PATH`. `install.sh` / `doctor` should auto-detect `$HOME/.local/bin/agy` and write the absolute `agy.binary_path`.
   - Tailscale is NOT installed on this host. `pairing` / `doctor` / `install.sh` MUST fall back gracefully when `tailscale` is absent (e.g., report a clear diagnostic warning and accept an explicit private/loopback `server.listen` address while preserving the `0.0.0.0` refusal guard unless `--allow-all-interfaces` is explicitly passed).
   - Handle Go zero-time `"0001-01-01T00:00:00Z"` in `session/list` responses.

### For `@android-core` & `@android-ui` (`agy-mobile`)
1. **Dynamic Config Pickers**:
   - Populate Model, Thinking Level, and Mode selectors dynamically from the `configOptions` / `modes` returned by Bridge (note: 4 modes exist including `auto`; thinking levels vary per model, e.g., `low`/`medium`/`high`/`xhigh`).
2. **Session Titles & Timestamps**:
   - Expect `session_info_update` / updated titles after the first prompt, and defensively handle empty or zero (`0001-01-01T00:00:00Z`) timestamps from historical sessions.
3. **Host Build Environment**:
   - Java/JDK and Android SDK are NOT installed on this Ubuntu host (though Maven Central, Google Android Maven, and Gradle distributions are reachable over HTTPS). Include standard Gradle Wrapper files so builds and JVM tests can run cleanly on any machine or CI runner with JDK 17 + Android SDK.

### For `@verifier`
- Go 1.23.1, Git 2.34.1, `agy` 1.5.14 (authenticated!), and `proxy.golang.org` are all ready on this host, so full `go test -race ./...`, `go build`, and live end-to-end `agy-bridge` + real `agy acp` streaming/cancel integration tests CAN run right here (remember to pass explicit `binary_path: "$HOME/.local/bin/agy"` in temporary test configs).
- Android Gradle tests/APK build cannot run directly on this host due to absent JDK & Android SDK unless installed separately.
