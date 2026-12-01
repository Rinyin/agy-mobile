# AgyMobile 系统架构与协议设计规格书

> **版本**：v1.0  
> **目标平台**：Android（客户端） + Ubuntu 24.04 LTS（服务端）  
> **核心协议**：Google Antigravity CLI `agy acp`（Agent Client Protocol v1 / stdio JSON-RPC 2.0）  
> **使用定位**：个人单用户、私网闭环（Tailscale / WireGuard）、多服务器支持

---

## 1. 项目概述与范围边界

### 1.1 核心目标
构建一套轻量、安全、断网不中断的移动端远程控制系统，让用户在 Android 手机上通过私有网络（Tailscale / WireGuard）无缝控制一台或多台 Ubuntu 24.04 服务器上运行的 Google Antigravity (`agy acp`) Agent。

### 1.2 首版（v1）功能范围

| 模块 | 包含能力 |
| :--- | :--- |
| **核心对话与流式渲染** | 实时流式接收 Agent 文本（Markdown + 代码块）、可折叠思考过程（Thoughts）、工具调用状态/参数/输出、执行计划（Plan）、中断当前生成（`session/cancel`） |
| **多服务器与多项目会话** | 支持保存并切换多台 Ubuntu 服务器；按服务端白名单切换项目目录（`cwd`）；新建、列出、加载、恢复与关闭历史会话；支持多会话并发运行 |
| **模型与运行参数控制** | 会话内切换可用模型、思考强度（`Low` / `Medium` / `High` / `Extra` / `Max`）、运行模式（标准审批 / Plan 规划 / 自动接受文件编辑）及可选 `--sandbox` 沙箱开关 |
| **分级权限审批与通知** | 遵循服务器既有 `agy` 权限规则；触发审批时通过前台保活服务（Foreground Service）实时弹出系统通知——低风险支持通知栏快捷审批，高危操作（如 Shell 命令、删除文件）跳转 App 查看完整内容后确认；审批默认持续等待不自动超时 |
| **代码 Diff 审阅** | 可视化展示当前会话/工作区的变更文件列表与行级红绿 Diff |
| **附件上传** | 支持手机端选择图片/截图/文件发送给 Agent（图片走 ACP 原生 `image` 内容块，普通文件经服务端临时目录隔离落盘后以路径/上下文传入） |
| **只读文件浏览与 Git 面板** | 在白名单项目目录内浏览目录树、只读查看源代码文件、查看 `git status` / `git diff` / `git log` |
| **部署与配对** | Ubuntu 24.04 单文件二进制 + `systemd` 一键安装脚本；终端打印配对二维码，手机扫码录入服务器地址与 Token |

### 1.3 明确不纳入 v1 的范围（Out of Scope）
- ❌ 语音输入 / 实时语音对话（实测 `agy acp` 当前 `promptCapabilities.audio = false`，且用户明确不需要）
- ❌ 内置远程交互式终端（WebSocket PTY）
- ❌ 多用户账号系统、权限租户隔离或公网多租户部署
- ❌ 第三方推送中转（FCM / ntfy / Gotify），v1 采用完全私网闭环方案

---

## 2. Google Antigravity ToS 合规性核验

在设计阶段已核对官方条款与文档：
- 官方服务条款：`https://antigravity.google/terms`
- 官方 FAQ：`https://antigravity.google/docs/faq`
- 官方 ACP 文档：`https://antigravity.google/docs/ide/extensions/acp`

### 2.1 官方条款核心原文摘要
> *“Do not abuse, harm, interfere with, or disrupt the Service. This includes, but is not limited to: (a) using entitlements or credentials (such as OAuth tokens) provided by the Antigravity service directly within third-party software, tools, or services outside the official Antigravity runtime; (b) modifying or bypassing the Antigravity runtime, or repurposing the Antigravity harness to act as a raw model proxy for an external agent loop or inference backend; or (c) sharing, pooling, or reselling individual entitlements across multiple users. **However, running the unmodified Antigravity harness through its supported interfaces—such as wrapping it with a third-party UI (e.g., via agent client protocol)... is permitted.**”*

### 2.2 本方案合规约束矩阵（实施红线）

| 条款要求 | 本方案实现策略 | 合规状态 |
| :--- | :--- | :---: |
| **禁止篡改或绕过官方运行时** | Ubuntu Bridge 仅作为标准 ACP 客户端启动**未经修改的官方 `agy acp` 二进制**，严格通过官方 stdio JSON-RPC 接口交互 | ✅ 完全合规 |
| **禁止提取/复用 Antigravity OAuth 凭证** | Bridge 与 Android 端**绝不读取、解析、缓存或传输** `~/.gemini/` 下的任何 Google OAuth Token；登录态完全由用户在服务器终端执行 `agy` 或 `agy acp --login` 在官方运行时内维护 | ✅ 完全合规 |
| **禁止充当原始模型推理代理** | Bridge 不暴露 OpenAI/Gemini 兼容推理接口，不驱动外部自研 Agent Loop，仅作为官方 `agy acp` 的远程 UI 传输与状态缓冲层 | ✅ 完全合规 |
| **禁止多人共享/拼车/转售额度** | 单人自用架构，仅监听私有组网接口，使用个人独立 Token 访问自有服务器 | ✅ 完全合规 |
| **禁止伪造客户端身份绕过限制** | ACP `initialize` 握手时如实上报 `clientInfo`（如 `name: "agy-mobile"`），**严禁伪造** `JetBrains` / `Zed` / `Android Studio` / `Xcode` 身份以绕过第三方模型访问限制 | ✅ 强制约束 |
| **用户对 AI Agent 行为负全责** | 通过分级权限审批、防误触二次确认、代码 Diff 审阅与可选 `--sandbox` 确保用户在远程操控下具备充分监督与随时中断能力 | ✅ 强制约束 |

---

## 3. 系统总体架构

### 3.1 架构拓扑图

```mermaid
flowchart LR
    subgraph Android["Android 手机 (agy-mobile / Kotlin + Compose)"]
        UI["UI 层: 对话 / Diff / 文件与Git"]
        FG["ActiveTaskMonitorService\n(有活跃任务时驻留前台服务)"]
        NOTIF["通知栏分级审批\n(低危快捷放行 / 高危跳转确认)"]
        DB_A["本地存储\n(Room 缓存 + Keystore Token)"]
        UI <--> FG
        FG <--> NOTIF
        UI <--> DB_A
    end

    subgraph Mesh["Tailscale / WireGuard 私有加密网格"]
        WS["WSS / WS 事件流\n+ REST HTTPS/HTTP\n(Bearer Token)"]
    end

    subgraph Ubuntu["Ubuntu 24.04 服务器"]
        subgraph Bridge["agy-bridge (Go 单文件 systemd 守护进程)"]
            API["HTTP / WebSocket 网关\n(鉴权 / 限流 / 断线续传)"]
            MGR["ACP 会话与进程管理器\n(标准池 + 可选沙箱池)"]
            PERM["分级权限分类与挂起队列"]
            SQLITE["SQLite 事件缓冲库\n(单调 seq / 断线补发)"]
            FSGIT["只读文件与 Git 检视器\n(严格白名单路径边界)"]
            API <--> MGR
            API <--> PERM
            MGR <--> SQLITE
            MGR <--> PERM
            API <--> FSGIT
        end

        ACP_STD["agy acp --process-per-session\n(官方未修改二进制 / stdio JSON-RPC)"]
        ACP_SBX["agy acp --process-per-session --sandbox\n(按需懒启动 / 沙箱会话专用)"]
        REPO["白名单项目目录\n(/home/user/projects/...)"]

        MGR <== "stdin / stdout\nNDJSON JSON-RPC 2.0" ==> ACP_STD
        MGR <== "stdin / stdout\nNDJSON JSON-RPC 2.0" ==> ACP_SBX
        ACP_STD --> REPO
        ACP_SBX --> REPO
        FSGIT -. "只读" .-> REPO
    end

    FG <== "私有加密通道" ==> WS
    UI <== "REST / 上传" ==> WS
    WS <==> API
```

### 3.2 `agy acp` 实测能力基线
已通过本机 `agy acp`（实测版本 `Antigravity ACP Server v1.5.3`）握手验证其真实能力声明：

```json
{
  "protocolVersion": 1,
  "agentInfo": { "name": "Antigravity ACP Server", "version": "1.5.3" },
  "agentCapabilities": {
    "loadSession": true,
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
    "auth": { "logout": {} }
  }
}
```

关键工程推论：
1. **原生单进程多会话隔离**：使用官方 `--process-per-session` 参数后，`agy acp` 会在内部为每个会话拉起独立 worker 子进程，同时保持统一的前端 stdio 通道与全局 `session/list` 视图，非常适合多任务并发。
2. **按会话切换 `--sandbox` 的实现策略**：由于 `--sandbox` 是 `agy acp` 启动时的进程级标志而非单会话参数，Bridge 维护最多两个逻辑池：
   - **标准池（常驻）**：`agy acp --process-per-session`
   - **沙箱池（懒启动，仅当用户开启沙箱新建会话时拉起）**：`agy acp --process-per-session --sandbox`
   - Bridge 在 SQLite 中记录每个 `sessionId` 所属的池标识（`standard` 或 `sandbox`），路由透明且互不干扰。
3. **客户端工具能力声明**：Bridge 在 ACP `initialize` 时传 `clientCapabilities: {}`（不接管底层文件读写/终端执行），让官方 `agy acp` 直接使用其内置工具在 Ubuntu 宿主机执行操作，同时正常向 Bridge 回调 `session/request_permission` 与 `session/update`。

---

## 4. 核心协议与接口契约

### 4.1 Bridge ↔ `agy acp`（stdio JSON-RPC 2.0 映射）

Bridge 与 `agy acp` 之间采用按行分隔的 JSON-RPC 2.0（NDJSON over stdin/stdout），stderr 单独采集写入 Bridge 结构化日志（便于排查 `agy` 异常，避免污染 JSON-RPC 流）。

| 场景 | ACP JSON-RPC 方法 | 方向 | 关键说明 |
| :--- | :--- | :--- | :--- |
| 初始化握手 | `initialize` | Bridge → `agy` | 上报 `protocolVersion: 1`，`clientInfo: {"name":"agy-mobile-bridge","version":"1.0.0"}` |
| 列出历史会话 | `session/list` | Bridge → `agy` | 拉取服务端已有会话，并与 Bridge SQLite 中的运行状态/标题/项目归属合并 |
| 新建会话 | `session/new` | Bridge → `agy` | 传入白名单校验通过的 `cwd`（绝对路径） |
| 加载/恢复会话 | `session/load` / `session/resume` | Bridge → `agy` | `resume` 用于静默接管上下文（配合 Bridge SQLite 已有缓存，避免重复回放）；本地无缓存时用 `load` 回放历史 |
| 关闭会话 | `session/close` | Bridge → `agy` | 释放对应的 worker 进程资源 |
| 发送消息 | `session/prompt` | Bridge → `agy` | 支持结构化 `prompt` 内容块数组：文本（`text`）、图片（`image` base64）、嵌入式上下文/附件引用（`resource` / 路径提示） |
| 中断生成 | `session/cancel` | Bridge → `agy` | 取消当前正在进行的 turn |
| 切换配置项 | `session/set_config_option` / `session/set_mode` | Bridge → `agy` | 动态切换模型（Model）、思考强度（Thinking level：`low`/`medium`/`high`/`xhigh`/`max`）及执行模式（`default`/`plan`/`accept-edits`）；具体可用选项以 `session/new` 或 `session/load` 返回的 `configOptions`/`modes` 动态列表为准，**不写死枚举** |
| 流式状态推送 | `session/update` (Notification) | `agy` → Bridge | 解析 `agent_message_chunk`、`agent_thought_chunk`、`tool_call`、`tool_call_update`、`plan`、`config_option_update`、`current_mode_update` 等，落库 SQLite 并赋予全局单调 `seq` 后实时广播 |
| 权限请求 | `session/request_permission` (Request) | `agy` → Bridge | Bridge 挂起该 JSON-RPC `id`，计算风险等级、落库 `pending_permissions`、广播通知事件；收到 Android 审批后向 `agy` 返回对应 JSON-RPC Response |
| 凭证失效检测 | Error `-32000` (`Authentication required`) | `agy` → Bridge | Bridge 标记 `auth_status = "unauthenticated"` 并向手机端展示横幅：提示通过 SSH 登录服务器执行 `agy acp --login` |

> **实现注意**：实际开发 Phase 1 时，应在 Ubuntu 上先用 `agy-bridge doctor --probe` 记录一次真实 `session/new` 返回的完整 `modes` 与 `configOptions` JSON，以对齐具体字段命名（例如 `configId` / `value` 键名），同时对 `camelCase` 与 `snake_case` 做兼容反序列化。

---

### 4.2 Android ↔ Bridge REST API（`/api/v1`）

所有接口（除可选健康探针外）必须在 Header 携带：
```http
Authorization: Bearer <bridge-token>
```

统一错误格式：
```json
{
  "error": {
    "code": "PATH_OUT_OF_BOUNDS | UNAUTHORIZED | AGY_AUTH_REQUIRED | SESSION_BUSY | NOT_FOUND",
    "message": "人类可读错误描述"
  }
}
```

#### 核心端点清单

| 分类 | 方法与路径 | 说明 |
| :--- | :--- | :--- |
| **系统与状态** | `GET /api/v1/info` | 返回服务器名称、Bridge 版本、`agy` 版本与登录状态、当前 `latest_seq`、活跃任务数、待审批数 |
| **项目管理** | `GET /api/v1/projects` | 返回配置中的白名单项目列表（`id`, `name`, `path`, `git_branch`, `dirty_count`, `active_sessions`） |
| **会话管理** | `GET /api/v1/sessions?project_id=...` | 列出所有会话及其实时状态（`idle` / `running` / `waiting_permission` / `error`）、所属项目、沙箱标记、当前模型/模式/思考深度 |
| | `POST /api/v1/sessions` | 创建新会话：`{ "project_id": "proj-1", "sandbox": false, "title": "可选" }` |
| | `POST /api/v1/sessions/{id}/activate` | 确保历史会话已在 `agy acp` 中 `resume`/`load` 激活，并返回可用 `configOptions` 与 `modes` |
| | `DELETE /api/v1/sessions/{id}` | 关闭 ACP 会话并归档/删除本地记录 |
| **事件与消息** | `GET /api/v1/sessions/{id}/events?after_seq=0&limit=200` | 按单调 `seq` 拉取历史与断线期间错过的事件流 |
| | `POST /api/v1/sessions/{id}/prompt` | 发送用户输入：`{ "text": "...", "attachment_ids": ["att_1"] }`，立即返回 `{ "turn_id": "...", "accepted": true }`（流式结果走 WebSocket） |
| | `POST /api/v1/sessions/{id}/cancel` | 中断当前会话正在执行的 turn |
| | `PATCH /api/v1/sessions/{id}/config` | 切换会话选项：`{ "model": "...", "thinking_level": "high", "mode": "plan" }` |
| **附件上传** | `POST /api/v1/sessions/{id}/attachments` | `multipart/form-data` 上传图片或文件（单文件默认上限 20MB），返回 `{ "attachment_id", "kind": "image|file", "filename", "mime_type", "size" }` |
| **权限审批** | `GET /api/v1/permissions/pending` | 拉取当前全部未处理的权限审批请求 |
| | `POST /api/v1/permissions/{req_id}/respond` | 提交审批决定：`{ "option_id": "allow_once", "source": "app|notification" }`；支持幂等响应（已处理则返回当前结果而非报错） |
| **文件与 Git（只读）** | `GET /api/v1/projects/{pid}/tree?path=` | 列出项目相对路径下的子目录与文件元数据 |
| | `GET /api/v1/projects/{pid}/file?path=` | 只读获取文本文件内容（上限 1MB，自动检测二进制文件并返回拒绝预览提示） |
| | `GET /api/v1/projects/{pid}/git/status` | 返回当前分支、暂存/未暂存/未跟踪文件列表及增删行数统计 |
| | `GET /api/v1/projects/{pid}/git/diff?path=&staged=false` | 返回标准 Unified Diff（支持单文件或整个工作区） |
| | `GET /api/v1/projects/{pid}/git/log?limit=30` | 返回最近提交历史（hash、作者、时间、提交信息） |

---

### 4.3 Android ↔ Bridge WebSocket 事件总线（`/api/v1/ws`）

客户端连接：
```text
ws://<tailscale-ip>:<port>/api/v1/ws?after_seq=<last_acked_seq>
Header: Authorization: Bearer <bridge-token>
```

#### 统一事件信封（Server → Client）
```json
{
  "seq": 1042,
  "ts": "2026-12-01T15:30:00.123Z",
  "session_id": "sess_abc123",
  "type": "session.update",
  "payload": { ... }
}
```

#### 事件类型清单
| `type` | 触发时机 | 关键 `payload` 字段 |
| :--- | :--- | :--- |
| `sync.snapshot` | WS 连接建立后首包 | `latest_seq`, `active_task_count`, `pending_permissions[]`, `sessions_summary[]` |
| `turn.started` | 新一轮对话开始 | `turn_id`, `user_message`（含附件摘要） |
| `session.update` | 透传并规范化 ACP `session/update` | `kind`: `message_chunk` / `thought_chunk` / `tool_call` / `tool_call_update` / `plan` / `diff` / `config_update` |
| `permission.requested` | `agy acp` 发起权限审批 | `req_id`, `tool_name`, `title`, `summary`, `command_or_path`, `diff_preview`, `risk_level` (`low`/`high`), `options[]`（映射 ACP `optionId` 与标签） |
| `permission.resolved` | 审批完成（任一端处理或会话取消） | `req_id`, `decision_option_id`, `resolved_by` |
| `turn.completed` | 本轮对话正常结束 | `turn_id`, `stop_reason`, `changed_files_count` |
| `turn.failed` | 本轮异常或被取消 | `turn_id`, `error_code`, `message` |
| `server.status` | `agy` 进程重启或登录态变化 | `agy_ready`, `auth_status` |

#### 断线续传与并发交互时序图

```mermaid
sequenceDiagram
    participant App as Android (agy-mobile)
    participant FG as ForegroundService
    participant Bridge as Ubuntu agy-bridge
    participant AGY as agy acp (stdio)

    App->>Bridge: POST /sessions/{id}/prompt
    Bridge->>AGY: JSON-RPC session/prompt
    Bridge-->>App: 202 Accepted (turn_id)
    App->>FG: 启动前台保活服务 (活跃任务数 > 0)

    AGY-->>Bridge: session/update (thought / message / tool_call)
    Bridge->>Bridge: 写入 SQLite (seq=101..115)
    Bridge-->>FG: WS 推送 (seq=101..115)

    Note over App,FG: 手机锁屏并从 Wi-Fi 切换至 5G（WS 短暂断开）

    AGY->>Bridge: session/request_permission (id=42, run_command: "rm -rf build/")
    Bridge->>Bridge: 判定 risk_level=high，落库 pending_permissions (seq=116)

    FG->>Bridge: NetworkCallback 触发立即重连 WS (?after_seq=115)
    Bridge-->>FG: 补发 seq=116 (permission.requested, risk_level=high)
    FG->>App: 弹出高危审批通知（无一键放行，点击跳入 App 详情页）

    App->>Bridge: 用户核对命令后 POST /permissions/req_42/respond (allow_once)
    Bridge->>AGY: JSON-RPC Response (id=42, selected: allow_once)
    AGY-->>Bridge: 继续执行并完成 turn (seq=117..125)
    Bridge-->>FG: WS 推送 turn.completed (seq=125)
    FG->>App: 弹出“任务完成”通知；60秒无新活跃任务后自动停止前台服务
```

---

## 5. 分级权限审批与防误触设计

### 5.1 服务端风险分级规则（`permission_classifier.go`）
Bridge 在收到 `agy acp` 的 `session/request_permission` 时，基于工具类型与参数自动判定 `risk_level`：

| 风险等级 | 判定规则 | 通知栏交互行为 |
| :--- | :--- | :--- |
| **`low`（低风险）** | 仅涉及项目白名单内的普通文件写入/补丁编辑（非敏感配置文件、非删除操作）、只读工具、安全只读查询等 | 通知栏显示简短摘要 + **「允许一次」 / 「拒绝」** 快捷按钮；用户可直接在通知栏点击放行（调用 `BroadcastReceiver` 直接发 REST 请求） |
| **`high`（高风险 / 兜底默认）** | 任何 Shell / 终端命令执行、文件删除、修改 `.env` / SSH / 系统配置、涉及白名单目录外的路径、或**无法明确归类的未知工具（安全默认 fail-closed）** | 通知栏显示高危提醒 + **「打开 App 审阅」** 按钮（不提供一键允许）；点击后拉起 App 并直接弹出审批确认底栏（展示完整命令文本或 Diff 预览），需手动确认 |

### 5.2 关键边界条件处理
- **无限等待**：Bridge 与 `agy acp` 之间对 `session/request_permission` 不设超时自动拒绝，任务保持挂起直至用户处理或手动取消会话。
- **防重复提交与多端一致**：`POST /permissions/{req_id}/respond` 幂等处理；审批落库后立即广播 `permission.resolved`，Android 端收到后自动撤销对应系统通知并关闭弹窗。
- **锁屏安全**：对 `low` 级别通知栏快捷按钮，在 Android 端可配置“锁屏隐藏操作按钮（`setVisibility(VISIBILITY_PRIVATE)`）”，兼顾快捷与防口袋误触。

---

## 6. Ubuntu 24.04 Bridge 服务端详细设计（`agy-bridge`）

### 6.1 技术栈与选型理由
- **语言**：Go 1.23+（编译为单文件静态二进制，适配 `linux/amd64` 与 `linux/arm64`，Ubuntu 24.04 零运行时依赖，常驻内存约 15–30 MB）
- **WebSocket**：`github.com/coder/websocket`（原 `nhooyr.io/websocket`，支持上下文取消与并发写保护）
- **数据库**：`modernc.org/sqlite`（纯 Go 无 CGO SQLite，开启 WAL 模式，方便交叉编译与单文件部署）
- **二维码输出**：`github.com/mdp/qrterminal/v3`（终端直接输出清晰 ASCII 二维码）

### 6.2 推荐项目目录结构
```text
agy-bridge/
├── cmd/agy-bridge/
│   └── main.go                 # 子命令: serve | pair | doctor | token
├── internal/
│   ├── config/                 # YAML 配置加载、白名单校验、Token 管理
│   ├── acp/                    # stdio 子进程管理、JSON-RPC 2.0 编解码、标准池/沙箱池
│   ├── store/                  # SQLite WAL 存储、事件表、断线重放、附件清理
│   ├── permission/             # 挂起审批队列、风险分级器、幂等应答
│   ├── fsgit/                  # 只读目录树、文件内容读取、git status/diff/log 封装
│   ├── server/                 # HTTP REST 路由、WebSocket Hub、Bearer Token 中间件
│   └── pairing/                # Tailscale IP 自动探测与配对二维码生成
├── deploy/
│   ├── install.sh              # Ubuntu 24.04 一键安装脚本
│   ├── agy-bridge.service      # systemd 单元模板
│   └── config.example.yaml     # 配置示例
└── go.mod
```

### 6.3 SQLite 核心表结构
```sql
-- 会话元数据（与 agy acp session/list 合并）
CREATE TABLE sessions (
    session_id      TEXT PRIMARY KEY,
    project_id      TEXT NOT NULL,
    cwd             TEXT NOT NULL,
    pool            TEXT NOT NULL DEFAULT 'standard', -- standard | sandbox
    title           TEXT NOT NULL DEFAULT '',
    status          TEXT NOT NULL DEFAULT 'idle',     -- idle | running | waiting_permission | error
    model           TEXT DEFAULT '',
    thinking_level  TEXT DEFAULT '',
    mode            TEXT DEFAULT '',
    created_at      DATETIME NOT NULL,
    updated_at      DATETIME NOT NULL
);

-- 全局单调递增事件流（支撑断线续传与历史回放）
CREATE TABLE events (
    seq             INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id      TEXT NOT NULL,
    type            TEXT NOT NULL,
    payload_json    TEXT NOT NULL,
    created_at      DATETIME NOT NULL
);
CREATE INDEX idx_events_session_seq ON events(session_id, seq);

-- 挂起及历史权限审批记录
CREATE TABLE permissions (
    req_id          TEXT PRIMARY KEY,
    session_id      TEXT NOT NULL,
    rpc_id          TEXT NOT NULL,
    risk_level      TEXT NOT NULL,     -- low | high
    summary         TEXT NOT NULL,
    payload_json    TEXT NOT NULL,
    status          TEXT NOT NULL,     -- pending | resolved | cancelled
    decision        TEXT DEFAULT '',
    created_at      DATETIME NOT NULL,
    resolved_at     DATETIME
);

-- 附件元数据（实体文件存于独立临时目录，按 TTL 自动清理）
CREATE TABLE attachments (
    attachment_id   TEXT PRIMARY KEY,
    session_id      TEXT NOT NULL,
    kind            TEXT NOT NULL,     -- image | file
    filename        TEXT NOT NULL,
    mime_type       TEXT NOT NULL,
    size_bytes      INTEGER NOT NULL,
    disk_path       TEXT NOT NULL,
    created_at      DATETIME NOT NULL
);
```

> **数据保留策略**：后台协程定期清理超过 7 天的旧附件文件，以及单会话超过 50,000 条的旧流式碎片事件（并将已完成的连续 `message_chunk` / `thought_chunk` 合并压缩存储，避免数据库膨胀）。

### 6.4 配置文件示例（`~/.config/agy-bridge/config.yaml`，权限 `0600`）
```yaml
server:
  name: "ubuntu-dev-01"
  # 强烈建议绑定 Tailscale 虚拟网卡 IP（如 100.x.y.z），严禁默认绑定公网 0.0.0.0
  listen: "100.64.0.10:8787"
  token_sha256: "<sha256-of-bearer-token>"

agy:
  binary_path: "/usr/local/bin/agy"   # 显式绝对路径，避免 systemd PATH 缺失
  extra_env: []                       # 不存放明文 OAuth，仅用于必要环境变量（如 HTTP_PROXY）
  disable_telemetry: false

storage:
  data_dir: "/home/youruser/.local/share/agy-bridge"
  upload_dir: "/tmp/agy-bridge-uploads"
  max_upload_mb: 20
  attachment_ttl_hours: 168

projects:
  - id: "backend"
    name: "核心后端服务"
    path: "/home/youruser/projects/backend"
  - id: "infra"
    name: "运维脚本库"
    path: "/home/youruser/projects/infra"
```

### 6.5 附件处理细节（不污染项目 Git 状态）
1. 手机上传图片（PNG/JPEG/WebP）：存入 `upload_dir/<session_id>/`，发送 `session/prompt` 时转为 ACP 标准 `image` content block（base64 + mimeType），同时保留缩略图供历史展示。
2. 手机上传非图片文件（日志、PDF、代码、JSON 等）：存入 `upload_dir/<session_id>/<uuid>-<safe_filename>`（位于项目 Git 目录之外，不污染 `git status`）；发送 `session/prompt` 时通过 ACP `embeddedContext`（小文本文件）或在 prompt 中附加明确服务器路径提示，让 Agent 按需读取。

### 6.6 安全加固清单
- **路径穿越防护**：所有只读文件与目录接口先用 `filepath.Clean` + `filepath.EvalSymlinks` 解析真实路径，强制校验其必须以对应白名单项目真实根路径为前缀（禁止通过符号链接逃逸出项目目录）。
- **鉴权校验**：Token 采用 `crypto/subtle.ConstantTimeCompare` 常量时间比对，防止时序攻击；配置文件权限强制 `0600`。
- **网络暴露面**：默认通过 `tailscale ip -4` 自动探测并仅绑定 Tailscale 私网 IP；拒绝在未显式配置 `--allow-all-interfaces` 时监听 `0.0.0.0`。
- **进程归属**：以当前普通 Linux 用户运行 **User-level `systemd` 服务**（`systemctl --user enable --now agy-bridge` + `loginctl enable-linger $USER`），天然继承该用户的 `agy` 登录缓存、SSH key 与项目文件权限，无需 root 权限运行！

### 6.7 部署与二维码配对流程
1. 服务器安装并启用 linger：
   ```bash
   ./deploy/install.sh
   loginctl enable-linger $USER
   systemctl --user enable --now agy-bridge
   ```
2. 预检诊断：
   ```bash
   agy-bridge doctor
   # 检查项：agy 二进制存在性、agy acp 初始化与登录态、Tailscale 连通性、项目目录可读性、git 可用性
   ```
3. 终端打印配对二维码：
   ```bash
   agy-bridge pair
   ```
   二维码编码 URI（仅在终端本地展示，含临时或长期 Token）：
   ```text
   agybridge://v1/pair?name=ubuntu-dev-01&url=http%3A%2F%2F100.64.0.10%3A8787&token=<raw-token>
   ```
   Android App 扫码后自动测试 `GET /api/v1/info`，验证通过后加密保存服务器配置。

---

## 7. Android 客户端详细设计（`agy-mobile`）

### 7.1 技术栈
- **语言与 UI**：Kotlin 2.x + Jetpack Compose + Material 3（动态配色 + 跟随系统深色模式）
- **网络层**：OkHttp 4（REST + WebSocket 长连接与 Ping/Pong 心跳） + Kotlinx Serialization
- **本地存储**：Room（离线缓存会话列表与消息流，秒开无白屏） + Android Keystore（AES-GCM 加密存储各服务器 Bearer Token）
- **二维码扫描**：CameraX + ZXing / ML Kit Barcode Scanning（支持相册导入二维码或手动输入备用）
- **图片与渲染**：Coil（缩略图加载）、Compose 原生流式 Markdown + 语法高亮组件、自研轻量化 Unified Diff 行级渲染器

### 7.2 页面与信息架构

```text
主框架（ModalNavigationDrawer 侧边抽屉 + 顶部状态栏）
├── 侧边抽屉
│   ├── 服务器切换器（多台 Ubuntu 服务器 + 在线状态点 + “扫码添加服务器”）
│   ├── 项目筛选器（白名单项目列表 + Git 分支与变更数角标）
│   └── 会话列表（按活跃状态置顶：运行中 / 待审批红点 / 历史会话 + “新建会话”按钮）
│
├── 顶部全局活跃任务条（跨会话常驻提示）
│   └── 例：“2 个会话运行中 · 1 项待审批” → 点击一键直达待审批会话
│
└── 会话工作区（顶部 3 Tab 切换）
    ├── Tab 1: 对话（Chat）
    │   ├── 顶部参数条：Model 选择 / Thinking 深度 / 执行模式（标准|Plan|自动编辑） / Sandbox 标识
    │   ├── 消息流（LazyColumn）：
    │   │   ├── 用户消息（文本 + 附件缩略图/文件卡片）
    │   │   ├── 可折叠思考过程（Thinking 实时流式折叠卡）
    │   │   ├── 计划清单卡片（Plan 步骤进度）
    │   │   ├── 工具调用卡片（工具名、状态图标、入参摘要、可展开输出）
    │   │   └── Agent 回复（流式 Markdown + 代码块一键复制）
    │   ├── 权限审批悬浮卡 / BottomSheet（高危红标 + 命令/Diff 预览 + 选项按钮）
    │   └── 底部输入栏：附件按钮（图库/文件） + 输入框 + 发送 / 停止（Cancel）按钮
    │
    ├── Tab 2: 变更（Diff）
    │   ├── 变更文件列表（新增/修改/删除徽标 + `+N/-M` 统计）
    │   └── 行级红绿 Diff 视图（支持单文件切换、自动换行/横向滚动切换、手动刷新）
    │
    └── Tab 3: 文件与 Git（Files）
        ├── 目录树浏览器（面包屑导航 + 只读代码高亮查看器）
        └── Git 面板（当前分支、`git status` 列表、最近 `git log` 提交记录）
```

### 7.3 前台保活服务与 Android 14/15 兼容性设计
- **生命周期策略（省电与实时兼顾）**：
  - 当任意已连接服务器存在 `status == running` 或 `status == waiting_permission` 的会话时，启动 `ActiveTaskMonitorService` 前台服务并展示低打扰常驻状态通知（例如：“正在监控 1 个运行中任务”）。
  - 所有任务均回到 `idle` 且无待审批请求后，等待 60 秒宽限期自动调用 `stopSelf()` 释放前台服务。
- **Android 14 / 15 前台服务类型规范**：
  - Manifest 声明 `android:foregroundServiceType="remoteMessaging"`（或 `specialUse` 并附用途说明，避免 `dataSync` 在 Android 15 上被系统 6 小时强杀限制）。
  - 引导用户在首次配对时授予 `POST_NOTIFICATIONS` 权限，并可选一键跳转关闭电池优化（针对小米/华为/OPPO 等国产 ROM 后台查杀策略尤为重要）。
- **移动切网无缝恢复**：
  - 注册 `ConnectivityManager.NetworkCallback`：一旦检测到 Wi-Fi ↔ 5G 切换或 Tailscale VPN 接口恢复，**跳过退避等待**，立即重连 WebSocket 并携带本地 `last_acked_seq` 补发缺失事件。
  - 若连接异常断开，采用指数退避重试（1s → 2s → 4s → 8s → 最大 30s）。

---

## 8. 分阶段实施路线图（供服务器端落地执行）

建议按以下 5 个可独立验证的里程碑推进，每完成一个阶段即在 Ubuntu 24.04 上验收后再进入下一阶段：

### Phase 0：Ubuntu 24.04 服务器预检（动手前 5 分钟）
在 Ubuntu 服务器确认以下基础环境：
1. `agy --version` 与 `agy acp --help` 正常可用；
2. 已完成登录态缓存（执行 `agy acp --login` 或交互式 `agy` 登录，确认无 `-32000` 报错）；
3. Tailscale / WireGuard 已就绪并获取本机私网 IP（`tailscale ip -4`）；
4. 安装 Go 1.23+ 与 Git（`go version`, `git --version`）；
5. 确认服务器架构（`uname -m`：`x86_64` 或 `aarch64`）。

### Phase 1：`agy-bridge` 核心闭环（ACP 桥接 + 事件库 + 部署）
- 实现 Go 工程骨架、YAML 配置与白名单加载、`agy-bridge doctor` 与 `agy-bridge pair`（终端二维码）。
- 实现 `internal/acp`：拉起 `agy acp --process-per-session`（及按需沙箱池），完成 `initialize`、`session/new|list|load|resume|close`、`session/prompt`、`session/cancel`、`session/set_config_option`。
- 实现 SQLite WAL 事件库与单调 `seq` 写入。
- 实现 REST 核心端点与 `/api/v1/ws` 断线续传。
- **验收标准**：用 `curl` + `websocat` 经 Tailscale IP 创建会话、发送 prompt、实时收到流式 `session.update`、中途断开重连带 `after_seq` 无丢消息、中断生成生效；配置 `systemd --user` 后重启自动拉起。

### Phase 2：`agy-bridge` 权限分级、附件与只读文件/Git
- 实现 `session/request_permission` 挂起队列、风险分级器（`low` / `high`）与幂等审批接口。
- 实现附件上传接口（图片转 ACP `image` block；普通文件落盘隔离目录 + TTL 自动清理）。
- 实现防符号链接逃逸的只读目录树、文件内容查看、`git status` / `git diff` / `git log` 接口。
- **验收标准**：触发一个写文件与一个 Shell 命令权限请求，验证分别被正确分级为 `low` 与 `high` 并可通过 REST 放行/拒绝；验证路径穿越（如 `../../etc/passwd` 与恶意 symlink）均返回 `PATH_OUT_OF_BOUNDS`。

### Phase 3：`agy-mobile` Android 核心客户端
- 初始化 Kotlin + Jetpack Compose + Material 3 工程（Gradle KTS）。
- 实现多服务器管理 + 二维码扫码配对 + Keystore 加密存 Token。
- 实现侧边抽屉（服务器/项目/会话列表）与对话主界面（流式 Markdown、Thinking 折叠、工具调用卡、Plan 清单、模型/思考深度/模式选择器、停止按钮、App 内权限审批弹窗）。
- **验收标准**：真机安装 APK，在 Tailscale 下扫码连上 Ubuntu 服务器，完整跑通“新建会话 → 切换模型与思考深度 → 发消息看流式输出 → 审批文件修改 → 中断生成 → 切回历史会话”。

### Phase 4：`agy-mobile` 移动端进阶体验
- 实现 `ActiveTaskMonitorService` 前台保活服务、切网立即重连、`low`/`high` 分级系统通知与通知栏快捷审批。
- 实现「变更 Diff」行级红绿视图、「文件与 Git」只读浏览面板、图库/文件附件上传。
- **验收标准**：手机发起一个耗时 1 分钟的编码任务后锁屏并关闭 Wi-Fi 切到 5G；验证服务器任务不中断、审批请求及时弹出通知、低危可通知栏放行、高危点击跳入 App 详情确认、完成后收到完成通知且 60 秒后前台服务自动退出。

### Phase 5：自动化构建与加固
- 添加 GitHub Actions（或本地构建脚本）自动产出：
  - `agy-bridge-linux-amd64` / `agy-bridge-linux-arm64`
  - 已签名可直装的 `agy-mobile-release.apk`
- 补充单元与集成测试（ACP 协议解析 mock 测试、路径安全测试、断线续传序贯性测试）。

---

## 9. 服务器端落地开发提示（给实施 Agent 的关键备忘）
1. **先抓真实协议样本**：在写 `internal/acp` 解析结构体前，先在 Ubuntu 上实跑一次 `initialize` + `session/new` + `session/prompt` 并将原始 JSON-RPC 往返写入调试日志，确保完全贴合服务器上当前 `agy` 版本的精确字段名与 `configOptions` 结构。
2. **绝不缓存/转发 Google 凭证**：严禁触碰 `~/.gemini/` 中的认证文件，所有身份认证仅由 `agy acp` 自行处理。
3. **stdout 纯净原则**：`agy acp` 的 stdout 仅解析合法 JSON 行，偶发非 JSON 杂讯应记录告警日志而非导致管道崩溃；stderr 必须持续异步读取以防管道缓冲写满死锁。
4. **单会话单写锁**：Bridge 向 `agy acp` stdin 写入 JSON-RPC 帧必须加互斥锁保证每条 JSON 行完整输出，不发生并发交叉写坏帧。

---

## 10. v2 跨平台与 Windows 桌面端架构增补（Addendum）

> **版本**：v2.0（在完全兼容 v1.0 协议与 Android 客户端的前提下扩展）  
> **新增平台**：Windows 10/11 桌面端（`agy-desktop`，Tauri v2 + React/Vite/Rust） + Windows `agy-bridge`  
> **详细专题文档**：参见 [docs/WINDOWS_ARCHITECTURE.md](./docs/WINDOWS_ARCHITECTURE.md)

### 10.1 跨平台 `agy-bridge` 演进（Linux + Windows）
- **平台条件编译与安全边界**：
  - 信号处理拆分为 `signals_unix.go`（支持 `SIGHUP` 热重载）与 `signals_windows.go`（支持 `SIGINT`/`SIGTERM` 及配置文件轮询重载）。
  - 路径校验（`internal/config`、`internal/fsgit`）在 Windows 上严格处理盘符大小写、反斜杠、驱动器相对路径、UNC 路径、符号链接/Junction 逃逸，并**大小写不敏感地拦截 `.gemini`（含 NTFS 尾点/空格变体）**。
  - `ResolveAgyBinary` 兼容 Windows `agy.exe`、`%LOCALAPPDATA%\agy\bin\agy.exe`、`%USERPROFILE%\.local\bin\agy.exe` 与 `PATH`。
  - `internal/pairing` 过滤常见 Windows 虚拟/TUN/VM 网卡（如 Meta/Wintun/Hyper-V/WSL），优先选出 Tailscale `100.64.0.0/10` 或真实局域网私网 IP。
- **双监听器架构（Dual Listener）**：
  - 支持 `server.local_listen`（如 `127.0.0.1:<ephemeral>`，供本机 `agy-desktop` 零代理延迟直连）与 `server.listen`（如 `<tailscale-ip>:8787`，供 Android 手机或其他桌面端通过私网远程控制）。
- **免 TUN Windows 系统代理自动跟随（`internal/sysproxy`）**：
  - 支持 `system`（Windows 默认）/ `env`（Linux 默认）/ `manual` / `direct` 四种模式。
  - Windows 下通过 WinINET 注册表（`HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings`）及 WinHTTP PAC/WPAD API（针对 `https://daily-cloudcode-pa.googleapis.com` 解析）自动获取有效代理，向官方 `agy` 子进程注入 `HTTP_PROXY` / `HTTPS_PROXY` / `ALL_PROXY` / `NO_PROXY`。
  - 后台每 3 秒探测代理变更，结合活跃对话计数实行**智能热重载**：无活跃 turn 时立即优雅重启 ACP 进程池；存在活跃 turn 时设置 `reload_pending=true` 并在最后一轮 turn 完成后自动生效（亦可手动强制重载）。

### 10.2 v2 新增 REST / WebSocket 契约（向后兼容 v1）

| 分类 | 方法与路径 | 说明 |
| :--- | :--- | :--- |
| **系统代理** | `GET /api/v1/system/proxy` | 返回当前代理模式、生效来源（`wininet_registry` / `winhttp_pac` / `manual` / `env` / `direct`）、代理 URL、`reload_pending` 与 `active_turns`（亦内嵌于 `GET /api/v1/info` 的 `.proxy` 字段） |
| | `PUT /api/v1/system/proxy` | 动态切换代理模式与手动配置并原子落盘 `config.yaml`，广播 `proxy.updated` WS 事件 |
| | `POST /api/v1/system/proxy/reload` | 主动刷新系统代理并按需触发 ACP 进程池重载（支持 `force` 参数） |
| **动态工作区与配对** | `POST /api/v1/projects` / `DELETE /api/v1/projects/{pid}` | 动态注册/移出白名单工作区目录（仅改配置，绝不删除磁盘文件，强拦 `.gemini`） |
| | `GET /api/v1/pairing` / `POST /api/v1/pairing/rotate` | 读取当前配对 URI 或安全轮换 Bearer Token（更新内存哈希并原子写回配置） |
| **官方生态 CLI 封装** | `GET/POST /api/v1/ecosystem/mcp`、`POST .../mcp/{name}/enable\|disable`、`DELETE .../mcp/{name}` | 仅通过调用官方 `agy mcp` 子命令管理 MCP Server，绝不直接解析或修改 `~/.gemini` |
| | `GET /api/v1/ecosystem/plugins`、`POST .../plugins/install`、`POST .../plugins/{name}/enable\|disable`、`DELETE .../plugins/{name}` | 仅通过调用官方 `agy plugin` 子命令管理插件（并对输出脱敏） |
| | `GET /api/v1/ecosystem/agents` | 通过调用官方 `agy agents` 子命令列出可用 Agent / Subagent |
| **会话增强** | `GET /api/v1/sessions/{id}/commands` | 返回 ACP `available_commands_update` 缓存的官方 `/` 斜杠命令列表 |
| | `GET /api/v1/sessions/{id}/queue` / `DELETE .../queue/{queue_id}` | 运行中插队消息（Interjection Queue）查询与取消 |
| | `GET /api/v1/sessions/{id}/activity` | 返回子 Agent / Swarm 工具活动状态图谱 |
| | `GET /api/v1/quota` | 调用官方 `agy -p "/usage"` 与 `agy -p "/credits"` 获取账号模型配额与 AI Credits |

### 10.3 Windows 桌面端（`agy-desktop`）核心设计
- **壳层与通信（Tauri v2 / Rust）**：
  - `sidecar.rs`：托管打包的 `agy-bridge-x86_64-pc-windows-msvc.exe`，自动生成高熵 `agyb_` Token、配置双监听器、绑定 Windows Job Object（`JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`）防止孤儿进程。
  - `bridge_io.rs`：内置直连（`.no_proxy()`）与代理双 `reqwest::Client` 及 `tokio-tungstenite` WebSocket 通道，确保桌面端访问 `127.0.0.1` 与 Tailscale/私网 Bridge 永不被本机代理劫持。
  - `vault.rs`：使用 Windows DPAPI（`CryptProtectData` + 应用独立熵 + `CRYPTPROTECT_UI_FORBIDDEN`）加密存储本地与远程服务器 Token。
  - `pty.rs`：基于 `portable-pty` 的 Windows ConPTY 集成终端，对接前端 `xterm.js`。
  - `desktop_actions.rs`：支持唤起资源管理器、外部终端、VS Code/Cursor，以及通过 UTF-16LE Base64 `-EncodedCommand` 向 `wt.exe`/PowerShell 显式注入当前系统代理后启动官方 `agy acp --login`。
- **前端工作台（React 19 + TypeScript + Zustand + Tailwind v4）**：
  - 顺序激活会话（先 `activateSession` 再拉取事件/活动/命令，确保子会话钻取与历史回放无竞态）、切服重置右栏上下文、断线自动重连（保留 `auth_error` 不死循环）。

### 10.4 Android 客户端（`agy-mobile`）v2 同步
- 新增 `EcosystemSheet`（MCP / Plugins / Agents 全功能管理）、`SlashCommandPopover`（输入框 `/` 触发实时命令补全）、`ProxyStatusSheet`（查看/切换远端 Bridge 代理模式与重载）。
- 补齐标准 Gradle Wrapper（`gradlew` / `gradlew.bat` / `gradle-wrapper.jar`），确保 Windows 与 Linux 均可离线/开箱执行单元测试与 APK 构建。
