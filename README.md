# Antigravity Suite (`agy-desktop` + `agy-mobile` + `agy-bridge`)

> 通过官方未修改的 Google Antigravity CLI (`agy acp`)，在 **Windows 桌面端**与 **Android 手机端**提供统一、现代、安全、无需 TUN 虚拟网卡的本地与私网（Tailscale / WireGuard / LAN）双向 Agent 控制体验。

---

## v0.8.0 核心更新亮点

- **异步 ACP 冷启动与稳定性加固 (`agy-bridge` + Rust Sidecar)**：Bridge 监听端口先行就绪后再异步初始化 `agy acp`（启动中请求返回 `503 agy_starting` + `Retry-After`）；重构 SQLite WAL 读写分离连接池、退出清理与窗口重启句柄回收，补齐 ACP 发现隔离、令牌轮换并发互斥、附件读取大小/路径防放大、AgentViz 状态有界裁剪、私网监听地址约束及 Windows Job Object 强校验。
- **零泄密安全与 ToS 强门禁**：全链路统一脱敏代理 URL 凭证（日志、`/info`、`/diagnostics` 与事件流不再泄露代理密码，更新保留已保存凭据）；Token 轮换主动以 WebSocket `4401` 断连并驱动客户端安全重连；Go/Rust 统一强化 `.gemini`（含 NTFS ADS、尾点/空格与符号链接）拦截，绝不在校验无关路径时探测 `~/.gemini`；`release.yml` 新增清单版本一致性与 RL3 `clientInfo` 门禁及 `BridgeVersion` `ldflags` 注入。
- **跨设备已读同步、规范导出与脱敏系统诊断**：新增 `POST /api/v1/sessions/{id}/read` 与 `session.read` 实时广播（桌面端与手机端联动消除未读红点并展示 `attention_state` 优先级徽章）、服务端规范化会话导出 `GET /api/v1/sessions/{id}/export?format=markdown|json`（兼容旧版 Bridge 自动降级），以及自动脱敏的系统诊断面板 `GET /api/v1/diagnostics`（一键复制 JSON）。
- **Windows 桌面端 33Hz 流式性能、全面中文统一与可访问性**：消除流式输出期间的非必要全局重渲染与深拷贝、默认收起右侧检视面板、支持可持久化折叠侧边栏项目组、严格原样展示 ACP 动态思考强度标签；桌面端全部视图与弹窗完成统一中文文案（命令面板保留中英双语关键词检索），并在弹窗层引入嵌套焦点陷阱栈（`useFocusTrap`）与已完成回合的 `content-visibility: auto` 长会话滚动优化。
- **Android 移动端旗舰对齐体验**：补齐 Worktree 增删与会话创建、常用提示词片段（Snippets）、队列项编辑与折叠、会话内查找栏（匹配计数与上下跳转）、可折叠项目分组与 `待处理` / 排序筛选、Swarm 面板状态筛选与一键复制最新回复、词级行内 Diff 高亮、应用内浅色/深色/跟随系统主题切换、工作区项目与配对二维码/Token 轮换管理，以及流式上传上限与大文本高亮性能优化。

---

## 核心组件与特性概览

### 1. Windows 桌面端（`agy-desktop` · Tauri v2 + React + Rust）
- **开箱即用内嵌 Sidecar**：基于 Tauri v2（原生 WebView2，极低内存占用），内置打包 Go `agy-bridge` Sidecar；支持双监听（`127.0.0.1` 供本机直连 + Tailscale/私网 IP 供手机端扫码远程接管本机任务），并支持直接纳管多台远程 Linux/Windows `agy-bridge` 服务器，实现 **PC ↔ 手机 ↔ 服务器双向控制**。
- **Codex / OpenCode 风格柔和现代工作台**：浅色/深色主题自适应，支持流式 Markdown 与代码块高亮、可折叠思考过程（Thoughts）、工具调用卡片、执行计划（Plan）、多 Agent / Swarm 子会话钻取、`/` 斜杠命令补全、`@` 文件引用、图片与文件附件、行级红绿 Diff 审阅、只读文件树与 Git 面板。
- **免 TUN 模式 Windows 系统代理自动跟随**：无需开启 Clash / Mihomo / v2rayN 的 TUN 虚拟网卡！自动读取 Windows 系统代理（WinINET 注册表 + WinHTTP PAC/WPAD），实时为官方 `agy` 子进程注入 `HTTP_PROXY` / `HTTPS_PROXY` / `NO_PROXY`；本地回环与 Tailscale/私网 Bridge 通信走 Rust `.no_proxy()` 直连通道，彻底避免“代理软件劫持本地/私网流量”或“无 TUN 连不上 Google”。
- **Windows 原生集成**：
  - **ConPTY 内置终端**：基于 `portable-pty` + `xterm.js` 的原生 PowerShell / `pwsh` / `cmd` 抽屉终端，按当前项目目录自动切换。
  - **DPAPI 硬件级凭证加密库**：通过 Windows `CryptProtectData` 将本地/远程 Bridge Token 加密存储于 `%APPDATA%\agy-desktop\vault.dpapi`。
  - **Job Object 零残留进程清理**：主进程退出或崩溃时，Windows Job Object (`JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`) 自动清理 `agy-bridge` 与子进程。
  - **官方生态管理**：内置 MCP Servers、Plugins、Agents 图形管理弹窗、配额/Credits 查看器、系统托盘驻留与一键唤起官方 `agy acp --login`。
- **Wave 1–5 工作台生产力与交互增强**：
  - **全局命令面板、快捷键与快速跳转**：支持 `Ctrl/Cmd+K`（全能命令面板，集成跨会话消息全文检索 `GET /api/v1/sessions/search` 与 `/` 常用提示词片段）与 `Ctrl/Cmd+P`（工作区文件直达），内置零依赖 5 段式模糊匹配高亮、上下文感知 `when` 快捷键引擎（物理 `event.code` 匹配与 IME 组合输入防护）、`?` 快捷键速查弹窗；侧边栏支持多端活跃会话 `全部 / 待关注`（`Needs Attention`）筛选以及长按 `Alt`（200ms）显示 `1–9` 徽章并配合 `Alt+1..9` 快速切换会话。
  - **富交互输入框、上下文注入与队列编排**：支持跨会话持久化草稿、历史提示词回溯（`ArrowUp`/`ArrowDown`）、防抖且带过期拦截的递归模糊 `@` 文件引用与虚拟 `@diff` / `@staged` 上下文快捷注入（`agy-desktop/src/components/Composer.tsx`、`agy-desktop/src/lib/mentionSearch.ts`）、可拖拽/暂停的对话排队与插队转向（Queue & Steer，`Alt+↑` 召回队尾）、高上下文用量（`>=80%`）内联 `/compact` 触发胶囊与触发后陈旧百分比指示（`~NN%`），以及危险执行模式（`allow_always` / `bypass`）二次确认护栏。
  - **时间线、Swarm 面板与 Diff/Git 工作区**：支持折叠聚合工具调用批次、非继承 CSS `@property` 吸顶用户气泡裁剪（全宽不透明背景防透字，并在 `<280px` 紧凑视口自动退避）、权限待批动态跳转胶囊、会话内查找栏（`Ctrl/Cmd+F`）、右侧 Turn 大纲导航条与 `Swarm` 标签页活跃计数/状态筛选/「复制最新回复」（`agy-desktop/src/components/RightPane.tsx`）；支持 Unified / Split 自适应双栏词级 Diff（窄栏自动降级单栏）、Diff 文件头内联 `暂存 / 取消暂存 / 二次确认放弃` 操作、点击行号插入 `@path:Lxx`、`git log` 提交详情查看、Worktree 隔离弹窗以及可选后台任务提示音。
  - **持久 ConPTY 抽屉、安全与加载优化**：隐藏终端抽屉时保持活体 PTY 会话与滚动历史（`MAX_PTY_SESSIONS = 16`，并在读线程启动失败时清理残留 PTY），`agy-desktop/src/components/TerminalDrawer.tsx` 支持「发送到对话」（选区或最后 40 行剥离 ANSI 安全围栏插入输入框）与双击终端标签页内联重命名；配置严格 WebView2 CSP，并通过路由/面板 `lazy()` 懒加载与 Rollup `manualChunks` 代码分包显著缩减首屏 JS 体积（全程保持零新增第三方 npm 依赖）。

### 2. 跨平台守护进程（`agy-bridge` · Go 1.23+ 单文件静态二进制）
- **Linux (`amd64` / `arm64`) & Windows (`amd64`) 全支持**：零 CGO 依赖（纯 Go SQLite WAL），支持 `serve`、`pair`、`doctor`、`token` 命令。
- **Windows 系统代理感知与智能热重载**：后台每 3 秒监听系统代理变化，空闲时自动无感重载 `agy acp` 进程池；有活跃对话时自动标记 `reload_pending`，延迟到当前轮次结束再切换，绝不中断生成。
- **动态工作区与官方生态 API**：支持运行时增删白名单工作区目录、配对二维码/Token 轮换、`/api/v1/sessions/{id}/commands` 斜杠命令拉取，以及封装官方 `agy mcp` / `agy plugin` / `agy agents` CLI 的标准 REST 接口。
- **断网续传与分级权限审批**：SQLite WAL 全局单调事件流（`seq`）支持任意时刻断线补发；分级风险分类器（未知/Shell/删除/越界默认 fail-closed 高危），审批请求永不超时自动拒绝。
- **Wave 1–4 协议、Worktree 隔离与跨会话检索增强**：
  - **递归工作区索引与 Diff 加固**：新增 `GET /api/v1/projects/{pid}/files`（`agy-bridge/internal/fsgit/fs.go`），严格继承目录白名单、符号链接越界拦截与 `.gemini`（含 NTFS 尾点/空格及 Windows 8.3 短路径规范化）拒绝策略；`agy-bridge/internal/fsgit/git.go` 支持将未追踪 UTF-8/CJK 文本文件纳入 `git diff` 并新增只读 `GET /api/v1/projects/{pid}/git/show`（含 flag 注入拦截）。
  - **隔离 Worktree、受限 Git 写操作与私有 Git Ref 回合快照**：新增 `agy-bridge/internal/fsgit/worktree.go` 与 `agy-bridge/internal/server/git_handlers.go`（`GET/POST/DELETE /api/v1/projects/{pid}/worktrees` 与 `worktree_path` 作用域查询）、`agy-bridge/internal/fsgit/git_write.go`（`branches`/`checkout`/`stage`/`unstage`/`discard`/`commit`，绝不自动 push），以及 `agy-bridge/internal/fsgit/checkpoint.go`（基于独立临时 `GIT_INDEX_FILE` 写入私有 `refs/tern/checkpoints/...`，上限保留 30 轮次且零干扰用户分支、暂存区与 `reflog`）。
  - **会话元数据、跨会话检索与断线补偿**：新增 `PATCH /api/v1/sessions/{id}`（重命名/置顶/归档）、幂等 SQLite `PRAGMA table_info` / `CREATE INDEX IF NOT EXISTS` 增量迁移、跨会话全文检索接口 `GET /api/v1/sessions/search`（`agy-bridge/internal/store/search.go`，匹配标题与非思考链文本载荷）、有界 WebSocket `after_seq` 补发（`sync.truncated` 提示）及 `warm_pool` 运行时状态上报。

### 3. Android 客户端（`agy-mobile` · Kotlin + Jetpack Compose + Material 3）
- **实时远程控制多台 Linux / Windows 服务器**：扫码配对（`agybridge://v1/pair?...`）、Android Keystore AES-GCM 加密存储 Token、`remoteMessaging` 前台保活服务、切网秒级断线续传、低危通知栏快捷审批与高危入 App 审阅。
- **全面同步 v2 与 Wave 1–5 能力**：
  - **生态管理面板（Ecosystem Sheet）**：移动端直接查看/启停/增删 MCP Servers、安装/管理 Plugins、查看 Agents 列表。
  - **斜杠命令与递归 `@` 文件引用**：输入 `/` 实时检索当前会话官方 `agy` 支持的斜杠命令；接入递归工作区文件索引（兼容旧版 Bridge `404/405` 自动回退）、150ms 防抖、过期结果保护及端内多段模糊匹配。
  - **服务端代理状态与切换面板（Proxy Status Sheet）**：实时查看远端 Windows/Linux Bridge 的 `system` / `env` / `manual` / `direct` 代理状态，支持远程修改或手动触发安全重载。
  - **非破坏性 Room 增量迁移与会话搜索**：移除破坏性重建迁移，通过幂等 `MIGRATION_5_6`（`AgyDatabase.kt` v5→v6）完整保留既有服务器、会话与设置；支持本地筛选与防抖跨会话消息全文检索（`GET /api/v1/sessions/search`，不支持时静默回退）、持久化重命名/置顶/归档及删除二次确认。
  - **移动端 Diff / Git 快捷操作 / Worktree / 对话可靠性**：行级红绿 Unified Diff、只读文件树、`git status` / `git diff` / `git log` 及可点击提交详情 Diff 弹窗、`agy-mobile/app/src/main/java/com/agymobile/ui/screens/FilesGitScreen.kt` 支持受保护 Git 快捷写操作（`stage` / `unstage` / 弹窗确认 `discard` / 本地 `commit`，自动隔离至 `wt:<slug>` 并在旧版 Bridge 返回 `404/405` 时隐藏）、分支切换与新建、`wt:<slug>` Worktree 上下文切换、回合 Checkpoints 列表与受保护回滚弹窗、`warm_pool` 预热状态展示与 `Sync` 断线补偿；`agy-mobile/app/src/main/java/com/agymobile/ui/screens/ChatScreen.kt`、`ToolCallCard.kt` 与 `OperationGroupCard.kt` 支持待审批时滚动按钮变形为 `待审批 N` 跳转胶囊、工具调用耗时展示、失败操作组自动保持展开以及 3 秒二次点击停止防误触保护。

---

## Google Antigravity ToS 合规说明

本项目严格遵循 [Google Antigravity 服务条款](https://antigravity.google/terms) 与 [ACP 官方文档](https://antigravity.google/docs/ide/extensions/acp)（核心红线，所有平台强制校验）：

1. **仅调用官方未修改二进制**：`agy-bridge` 与 `agy-desktop` 仅通过标准 stdio JSON-RPC 2.0 及官方 CLI 子命令驱动未修改的官方 `agy` 二进制（`agy acp --process-per-session [--sandbox]`、`agy -p "/usage"`、`agy -p "/credits"`、`agy mcp`、`agy plugin`、`agy agents`、`agy acp --login`）。
2. **零接触认证凭证**：Bridge、Windows 桌面端与 Android 端**绝不读取、解析、缓存或转发** `~/.gemini/` 或 `%USERPROFILE%\.gemini\` 下的任何文件与 Google OAuth Token；所有路径校验均在 Windows 下大小写不敏感地拦截 `.gemini`（含符号链接/Junction/NTFS 尾点变体），登录态完全由用户在官方 `agy` 运行时内维护。
3. **如实上报客户端身份**：ACP `initialize` 握手固定上报 `clientInfo: {"name":"agy-mobile-bridge","version":"1.0.0"}` 与 `clientCapabilities: {}`，绝不伪造 JetBrains / Zed / Android Studio / Xcode 身份。
4. **单人私网自用**：不提供任何 OpenAI/Gemini 原始模型推理代理，不对外暴露公网服务；默认拒绝监听 `0.0.0.0` / `::`（除非显式传入 `--allow-all-interfaces`）。

---

## 仓库结构

```text
.
├── DESIGN_SPEC.md                      # 系统架构与协议设计规格书（含 v2 跨平台增补）
├── docs/
│   ├── ENVIRONMENT_AND_ACP_PROBE.md    # 宿主机预检与真实 agy acp 线协议抓包记录
│   └── WINDOWS_ARCHITECTURE.md         # Windows 桌面端、免 TUN 系统代理与安全架构详解
├── agy-desktop/                        # Windows 桌面端（Tauri v2 + React 19 + Vite + Rust）
│   ├── src/                            # 前端工作台 UI、状态机、API/IPC 适配、单元测试
│   └── src-tauri/                      # Rust 后端：Sidecar/Job Object、DPAPI、ConPTY、WinINET/WinHTTP
├── agy-bridge/                         # 跨平台守护进程（Go 1.23+, Linux & Windows 单文件二进制）
│   ├── cmd/agy-bridge/                 # CLI: serve | pair | doctor | token
│   ├── internal/                       # config, acp, store, permission, fsgit, sysproxy, ecosystem, server, pairing
│   └── deploy/                         # install.sh, agy-bridge.service, config.example.yaml
├── agy-mobile/                         # Android 客户端（Kotlin + Jetpack Compose + Material 3）
├── scripts/
│   ├── build-bridge.sh                 # Linux/macOS 交叉编译 Bridge（linux/amd64, linux/arm64, windows/amd64）
│   ├── build-bridge.ps1                # Windows PowerShell 交叉编译 Bridge + SHA256SUMS
│   ├── build-desktop.ps1               # Windows 一键打包 Tauri v2 NSIS 安装包 + Portable ZIP
│   └── build-android.sh                # Linux/macOS Android 单元测试与 APK 构建脚本
└── .github/workflows/
    ├── ci.yml                          # Push（main/master/dev）/PR 自动测试与跨平台产物构建（Linux/Windows/Android）
    └── release.yml                     # v* 标签自动发版（Bridge 三平台 + Windows 安装包/便携版 + Android APK）
```

---

## 快速开始

### 1. Windows 桌面端（`agy-desktop`）

#### 前置条件
1. Windows 10 / 11（64 位，内置 Microsoft Edge WebView2）。
2. 已安装官方 `agy` CLI（默认路径 `%LOCALAPPDATA%\agy\bin\agy.exe` 或在 `PATH` 中）；若尚未登录，可在桌面端启动后点击 **Launch Official `agy acp --login`**。
3. **代理说明**：只需照常开启 Clash / Mihomo / v2rayN 的「系统代理」或 PAC，**无需开启 TUN 模式**；桌面端会自动将系统代理注入 `agy` 子进程，同时保持本地/Tailscale 连接直连不绕路。

#### 安装与运行
- **安装包方式**：从 GitHub Releases 下载 `Tern_<version>_x64-setup.exe`（NSIS 当前用户安装器，无需管理员权限），安装后直接启动。
- **便携免安装方式**：下载 `agy-desktop-windows-amd64-portable.zip`，解压后保持 `Tern.exe` 与 `agy-bridge.exe` 同目录，双击 `Tern.exe` 运行。
- **手机扫码控制本机 Windows**：打开桌面端右上角 **Pair Mobile**，用 Android `agy-mobile` 扫描二维码即可通过 Tailscale/局域网远程控制本机正在运行的 Antigravity 会话。

#### 本地开发与打包（Windows PowerShell）
需要工具链：Go 1.23+、Node.js 22+、Rust `stable-x86_64-pc-windows-msvc` 与 Visual Studio C++ Build Tools / Windows SDK。

```powershell
# 一键运行 Go + Frontend + Rust 全部单元测试，并构建 NSIS 安装包与 Portable ZIP 到 dist/
.\scripts\build-desktop.ps1 -RunTests

# 仅构建跨平台 agy-bridge 二进制（linux/amd64, linux/arm64, windows/amd64 + SHA256SUMS）
.\scripts\build-bridge.ps1 -Test
```

产物输出至 `dist/`：
- `dist/Tern_*_x64-setup.exe`（Windows NSIS 安装器，内含真实 `agy-bridge` sidecar）
- `dist/agy-desktop-windows-amd64-portable.zip`（Windows 便携压缩包）
- `dist/SHA256SUMS-desktop.txt`

---

### 2. Linux / Windows 独立服务端部署（`agy-bridge`）

#### Ubuntu 22.04 / 24.04 LTS 一键部署（无需 root）
1. 确认已安装官方 `agy` 并完成登录（`agy acp --login`），接入 Tailscale（`tailscale ip -4`）。
2. 运行安装脚本并启用用户级 `systemd` 服务：

```bash
./agy-bridge/deploy/install.sh
loginctl enable-linger "$USER"
systemctl --user enable --now agy-bridge
```

3. 自检诊断与终端扫码配对：

```bash
~/.local/bin/agy-bridge doctor --config ~/.config/agy-bridge/config.yaml
~/.local/bin/agy-bridge pair --config ~/.config/agy-bridge/config.yaml
journalctl --user -u agy-bridge -f
```

#### Windows 独立命令行运行（可选，桌面端用户无需手动运行）
```powershell
.\dist\agy-bridge-windows-amd64.exe doctor --config "$env:APPDATA\agy-bridge\config.yaml"
.\dist\agy-bridge-windows-amd64.exe serve --config "$env:APPDATA\agy-bridge\config.yaml"
.\dist\agy-bridge-windows-amd64.exe pair --config "$env:APPDATA\agy-bridge\config.yaml"
```

> **配置与安全提示**：
> - Linux 下配置文件强制 `0600` 权限；Windows 下使用用户级 `%APPDATA%` 隔离并支持运行期热重载。
> - `server.listen` 建议绑定 Tailscale 私网 IP（如 `100.64.0.10:8787`），未显式传入 `--allow-all-interfaces` 时拒绝监听 `0.0.0.0` / `::`。

---

### 3. Android 客户端（`agy-mobile`）

1. **获取 APK**：从 GitHub Releases 下载 `agy-mobile-release.apk`（或自行构建 `dist/agy-mobile-debug.apk`）并安装到 Android 8.0+ 设备。
2. **接入私网**：开启并连接至同一 Tailscale / WireGuard 或局域网。
3. **扫码配对**：在 App 中点击「添加服务器」，扫描 Ubuntu 终端 `agy-bridge pair` 或 Windows 桌面端弹窗展示的二维码，Token 自动存入 Android Keystore（AES-GCM）。
4. **本地构建（Windows / Linux / macOS）**：需 JDK 17 与 Android SDK 35。

```powershell
# Windows
cd agy-mobile
.\gradlew.bat --no-daemon testDebugUnitTest assembleDebug
```

```bash
# Linux / macOS
./scripts/build-android.sh debug
```

---

## CI/CD 自动化工作流

- **CI (`.github/workflows/ci.yml`)**：针对 `main`、`master`、`dev` 分支的 `push`、`pull_request` 以及手动 `workflow_dispatch` 自动运行：
  - `bridge-test-and-build`（Ubuntu）：`go vet`、`go test -race`、交叉编译 `linux/amd64` + `linux/arm64` + `windows/amd64` 及 `SHA256SUMS`。
  - `bridge-windows-test`（Windows）：Windows 原生 `go vet` & `go test`（含 WinINET/WinHTTP 代理与路径安全测试）。
  - `desktop-windows-test-and-build`（Windows）：构建 Go Sidecar、运行 `npm test` + `npm run build` + `cargo test`，并通过 `scripts/build-desktop.ps1` 产出真实 NSIS 安装包与便携 ZIP。
  - `android-test-and-build`（Ubuntu）：JDK 17 + Gradle 8.11.1 单元测试与 Debug APK 构建。
- **Release (`.github/workflows/release.yml`)**：推送 `v*` 标签（或手动 `workflow_dispatch`）时并行构建 Linux/Windows Bridge、Windows NSIS + Portable ZIP、签名/回退 Android APK，生成统一 `SHA256SUMS` 并自动发布 GitHub Release。

---

## 相关文档

- 系统架构与协议设计规格书（v1 + v2 跨平台增补）：[DESIGN_SPEC.md](./DESIGN_SPEC.md)
- Windows 桌面端、免 TUN 系统代理与安全架构详解：[docs/WINDOWS_ARCHITECTURE.md](./docs/WINDOWS_ARCHITECTURE.md)
- Phase 0 宿主机环境审计与真实 `agy acp` 线协议样本：[docs/ENVIRONMENT_AND_ACP_PROBE.md](./docs/ENVIRONMENT_AND_ACP_PROBE.md)

---

## 开源致谢与引用声明

本项目（`agy-bridge` + `agy-desktop` + `agy-mobile`）在交互体验、状态机设计与本地 Worktree/Git 编排实现过程中，参考并适配了以下开源项目的部分算法逻辑与交互模式（前端能力均以零新增第三方 npm 依赖的方式自行实现，未直接打包上游完整组件库）：

| 上游项目 | 仓库地址 | 开源协议 | 参考版本 (Commit) | 在本仓库中实际适配或借鉴的模块与机制 |
|---|---|---|---|---|
| **T3 Code** | [pingdotgg/t3code](https://github.com/pingdotgg/t3code) | MIT | `37abfb40` | `agy-desktop`：`agy-desktop/src/lib/keybindings.ts`（`when` 上下文表达式、物理 `event.code` 与 macOS Option/AltGr 匹配）、`agy-desktop/src/App.tsx` & `agy-desktop/src/components/Sidebar.tsx`（长按 `Alt` 200ms 显示 `1–9` 徽章与 `Alt+Digit1..9` 快速跳转）、`agy-desktop/src/components/QueuedRunsTray.tsx` & `agy-desktop/src/components/Composer.tsx`（排队折叠阈值、焦点保持与 `Alt+ArrowUp` 召回队尾）、`agy-desktop/src/components/DiffStatLabel.tsx`（紧凑等宽 `+N -M` 统计）、`agy-desktop/src/components/TimelineItems.tsx`（折叠工具调用批次）、`agy-desktop/src/lib/threadStatus.ts`（状态派生映射）；`agy-bridge`：`agy-bridge/internal/fsgit/checkpoint.go` & `agy-bridge/internal/server/git_handlers.go`（私有 Git Ref 回合快照、clean-HEAD 快速路径与恢复接口）。 |
| **Orca** | [stablyai/orca](https://github.com/stablyai/orca) | MIT | `66c1dc41` | `agy-desktop`：`agy-desktop/src/lib/mentionSearch.ts` & `agy-desktop/src/components/Composer.tsx`（`/logout` 会话内屏蔽规则及 `/compact` 后上下文陈旧 `%` 追踪）、`agy-desktop/src/lib/threadStatus.ts`（`approval > failed > running > unread` 优先级排序与 `WeakMap` 搜索缓存）；`agy-bridge`：`agy-bridge/internal/fsgit/worktree.go`（`.git` `gitdir:` 身份校验与 Windows 文件锁重试移除策略）。 |
| **OpenCode** | [anomalyco/opencode](https://github.com/anomalyco/opencode) | MIT | `8bffead6` | `agy-desktop`：`agy-desktop/src/lib/mentionSearch.ts`（150ms 防抖、加载期间保留旧列表高度与过期结果拦截）、`agy-desktop/src/components/QueuedRunsTray.tsx` & `agy-desktop/src/lib/composerDraftStore.ts`（贴合输入框的排队抽屉、暂停恢复语义与编辑草稿暂存）、`agy-desktop/src/state/chatAccumulator.ts`（工具流折叠归组逻辑）；`agy-mobile`：`agy-mobile/app/src/main/java/com/agymobile/ui/components/FileMentionPopover.kt`、`agy-mobile/app/src/main/java/com/agymobile/state/AgyUiState.kt` & `agy-mobile/app/src/main/java/com/agymobile/state/AgyMainViewModel.kt`（`@` 文件引用防抖与过期点选保护）。 |
| **Hermes Agent** | [NousResearch/hermes-agent](https://github.com/NousResearch/hermes-agent) | MIT *(仅参考源码逻辑；绝未复用 Nous Google Cloud OAuth Client ID 或任何认证流程)* | `2c696ead` | `agy-desktop`：`agy-desktop/src/lib/composerDraftStore.ts`、`agy-desktop/src/state/useAppStore.ts` & `agy-desktop/src/components/Composer.tsx`（Stop/Esc 排队驻留、有界自动重试退避与 `withPreEditDraft` 编辑冲突草稿回退）、`agy-desktop/src/lib/mentionSearch.ts`（引用标签格式化与带空格路径引号转义）、`agy-desktop/src/lib/useStickyPromptClip.ts` & `agy-desktop/src/index.css`（非继承 `@property` 吸顶裁剪）、`agy-desktop/src/components/ChatCanvas.tsx`（待审批时悬浮胶囊切换为「跳转至审批」）；`agy-bridge`：`agy-bridge/internal/fsgit/git.go`、`agy-bridge/internal/fsgit/worktree.go` & `agy-bridge/internal/fsgit/checkpoint.go`（禁用 `core.hooksPath` / `core.fsmonitor` 与剥离危险环境变量、`skip-worktree` 清理防护及 `GIT_INDEX_FILE` 临时索引构建）。 |
| **Emdash** | [generalaction/emdash](https://github.com/generalaction/emdash) | Apache-2.0 | `ba9adf09` | `agy-desktop`：`agy-desktop/src/lib/fuzzy.ts` & `agy-desktop/src/lib/mentionSearch.ts`（零依赖 5 段式模糊匹配与高亮索引计算）、`agy-desktop/src/lib/keybindings.ts` & `agy-desktop/src/lib/ime.ts`（`event.code` 位置键规范化与 IME 组合输入防护）、`agy-desktop/src/components/modals/WorktreeModal.tsx`（Worktree Git 执行计划前端对接）；`agy-mobile`：`agy-mobile/app/src/main/java/com/agymobile/model/FileMentionMatcher.kt`（多级路径/文件名模糊排序）；`agy-bridge`：`agy-bridge/internal/fsgit/fs.go`、`agy-bridge/internal/fsgit/git.go`、`agy-bridge/internal/fsgit/worktree.go` & `agy-bridge/internal/fsgit/git_write.go`（Worktree 路径规范化与 `-` 前缀 ref/分支参数注入拦截）。 |

> **Google Antigravity ToS 合规重申**：上述借鉴与适配严格限定于客户端交互体验、本地/工作树纯 Git 编排以及标准 ACP 协议展示层；本项目始终仅通过标准 stdio JSON-RPC 2.0 与官方 CLI 子命令驱动未修改的官方 `agy` 二进制，**绝不读取 `~/.gemini/` 凭证、绝不伪造 `clientInfo`、绝不复用第三方 OAuth Client ID、也绝不提供原始模型推理代理或外部自驱动循环**。

---

## 许可证

本项目基于 MIT 协议开源，完整条款见 [LICENSE](LICENSE)。
部分适配自上游开源项目的代码与交互逻辑均保留其原始 MIT / Apache-2.0 归属声明（详见上方「开源致谢与引用声明」表格）。
