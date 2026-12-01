# Antigravity Suite (`agy-desktop` + `agy-mobile` + `agy-bridge`)

> 通过官方未修改的 Google Antigravity CLI (`agy acp`)，在 **Windows 桌面端**与 **Android 手机端**提供统一、现代、安全、无需 TUN 虚拟网卡的本地与私网（Tailscale / WireGuard / LAN）双向 Agent 控制体验。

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

### 2. 跨平台守护进程（`agy-bridge` · Go 1.23+ 单文件静态二进制）
- **Linux (`amd64` / `arm64`) & Windows (`amd64`) 全支持**：零 CGO 依赖（纯 Go SQLite WAL），支持 `serve`、`pair`、`doctor`、`token` 命令。
- **Windows 系统代理感知与智能热重载**：后台每 3 秒监听系统代理变化，空闲时自动无感重载 `agy acp` 进程池；有活跃对话时自动标记 `reload_pending`，延迟到当前轮次结束再切换，绝不中断生成。
- **动态工作区与官方生态 API**：支持运行时增删白名单工作区目录、配对二维码/Token 轮换、`/api/v1/sessions/{id}/commands` 斜杠命令拉取，以及封装官方 `agy mcp` / `agy plugin` / `agy agents` CLI 的标准 REST 接口。
- **断网续传与分级权限审批**：SQLite WAL 全局单调事件流（`seq`）支持任意时刻断线补发；分级风险分类器（未知/Shell/删除/越界默认 fail-closed 高危），审批请求永不超时自动拒绝。

### 3. Android 客户端（`agy-mobile` · Kotlin + Jetpack Compose + Material 3）
- **实时远程控制多台 Linux / Windows 服务器**：扫码配对（`agybridge://v1/pair?...`）、Android Keystore AES-GCM 加密存储 Token、`remoteMessaging` 前台保活服务、切网秒级断线续传、低危通知栏快捷审批与高危入 App 审阅。
- **全面同步 v2 能力**：
  - **生态管理面板（Ecosystem Sheet）**：移动端直接查看/启停/增删 MCP Servers、安装/管理 Plugins、查看 Agents 列表。
  - **斜杠命令补全（`/` Slash Command Popover）**：输入 `/` 实时检索当前会话官方 `agy` 支持的斜杠命令。
  - **服务端代理状态与切换面板（Proxy Status Sheet）**：实时查看远端 Windows/Linux Bridge 的 `system` / `env` / `manual` / `direct` 代理状态，支持远程修改或手动触发安全重载。
  - **变更审阅与文件浏览**：行级红绿 Unified Diff、只读文件树、`git status` / `git diff` / `git log`、官方配额与 AI Credits 查看器、附件上传。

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
    ├── ci.yml                          # Push/PR 自动测试与跨平台产物构建（Linux/Windows/Android）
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
- **安装包方式**：从 GitHub Releases 下载 `Antigravity_<version>_x64-setup.exe`（NSIS 当前用户安装器，无需管理员权限），安装后直接启动。
- **便携免安装方式**：下载 `agy-desktop-windows-amd64-portable.zip`，解压后保持 `Antigravity.exe` 与 `agy-bridge.exe` 同目录，双击 `Antigravity.exe` 运行。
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
- `dist/Antigravity_*_x64-setup.exe`（Windows NSIS 安装器，内含真实 `agy-bridge` sidecar）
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

- **CI (`.github/workflows/ci.yml`)**：每次 `push` / `pull_request` 自动运行：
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
