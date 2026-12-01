# Antigravity Windows Desktop & No-TUN Architecture (`agy-desktop` + `agy-bridge`)

本文档详述 `agy-desktop`（Tauri v2 Windows 桌面端）与跨平台 Go `agy-bridge` Sidecar 的集成架构、**免 TUN 模式 Windows 系统代理自动注入链路**、Windows 安全机制（DPAPI / Job Object / ConPTY）以及 Google Antigravity ToS 合规核验清单。

---

## 1. 总体进程与网络拓扑（Tauri v2 + Go Sidecar + 双监听）

`agy-desktop` 采用 **Tauri v2（Rust 原生宿主 + WebView2 前端）+ 官方 Go `agy-bridge` Sidecar** 的分层架构，既可作为本机独立 Windows IDE 助手使用，又可无缝作为远程控制中心管理其他 Linux/Windows 服务器，同时反向开放私网端口供 Android `agy-mobile` 随时扫码接管本机任务。

```mermaid
flowchart TB
    subgraph WinDesktop["Windows 10/11 本机 (Antigravity.exe / Tauri v2)"]
        UI["React 19 + Vite + Zustand + xterm.js\n(WebView2 渲染层)"]
        subgraph RustCore["Rust 宿主层 (src-tauri)"]
            IPC["Tauri Commands / Events IPC"]
            BIO["bridge_io.rs\nreqwest(.no_proxy()) + tungstenite WS"]
            VAULT["vault.rs\nWindows DPAPI 加密库\n(%APPDATA%\\agy-desktop\\vault.dpapi)"]
            PTY["pty.rs\nWindows ConPTY (portable-pty)"]
            WINP["sysproxy.rs\nWinINET + WinHTTP 探测/监听"]
            SIDECAR["sidecar.rs\nSidecar 生命周期 + Windows Job Object"]
            ACT["desktop_actions.rs\nExplorer / Editor / wt.exe agy acp --login"]
        end
        UI <--> IPC
        IPC <--> BIO
        IPC <--> VAULT
        IPC <--> PTY
        IPC <--> WINP
        IPC <--> SIDECAR
        IPC <--> ACT
    end

    subgraph BridgeSidecar["内嵌 Sidecar: agy-bridge-x86_64-pc-windows-msvc.exe"]
        L_LOCAL["Local Listener\n127.0.0.1:<ephemeral>"]
        L_REMOTE["Remote Listener\n<Tailscale/LAN Private IP>:8787"]
        PROXYMGR["internal/sysproxy.Manager\n(WinINET + WinHTTP PAC + 3s Watcher)"]
        ACP["internal/acp.PoolManager\n(Standard Pool / Lazy Sandbox Pool)"]
        ECO["internal/ecosystem & quota\n(官方 agy mcp/plugin/agents/usage/credits)"]
        DB["SQLite WAL\n(全局单调 seq 事件流 + 权限队列)"]
        L_LOCAL --> ACP
        L_REMOTE --> ACP
        L_LOCAL --> ECO
        L_REMOTE --> ECO
        ACP <--> DB
        PROXYMGR -. "注入 HTTP_PROXY / HTTPS_PROXY / NO_PROXY" .-> ACP
        PROXYMGR -. "注入代理环境变量" .-> ECO
    end

    AGY["官方未修改 agy.exe\n(agy acp --process-per-session)"]
    PROXYAPP["本机代理客户端\n(Clash / Mihomo / v2rayN 系统代理或 PAC)\n无需 TUN 虚拟网卡"]
    GOOGLE["Google Antigravity 云端服务"]
    MOBILE["Android agy-mobile\n(Tailscale / LAN 扫码双向控制)"]
    REMOTE_LINUX["远程 Ubuntu/Windows agy-bridge\n(Tailscale 私网)"]

    SIDECAR == "CreateJobObjectW + KILL_ON_JOB_CLOSE" ==> BridgeSidecar
    BIO == "直连 .no_proxy() (零代理干扰)" ==> L_LOCAL
    BIO == "直连 .no_proxy() (Tailscale 私网)" ==> REMOTE_LINUX
    MOBILE == "Tailscale / LAN 加密网格" ==> L_REMOTE
    ACP <== "stdio NDJSON JSON-RPC 2.0" ==> AGY
    AGY == "按注入的 HTTP(S)_PROXY 出口" ==> PROXYAPP
    PROXYAPP ==> GOOGLE
```

### 双监听器设计要点（Dual Listener）
1. **Local Listener（`server.local_listen`）**：`sidecar.rs` 启动前通过 `TcpListener::bind(("127.0.0.1", 0))` 分配空闲回环端口并写入 `%APPDATA%\agy-desktop\bridge-config.yaml`。桌面端本机 UI 始终经此回环地址与内嵌 Sidecar 通信，即使本机断网、切换 Wi-Fi 或重连 Tailscale，本地对话、终端与文件浏览也完全零中断。
2. **Remote Listener（`server.listen` & `server.extra_listen`）**：自动通过 `detect_all_private_ips` 收集所有活跃的 Tailscale (`100.64.0.0/10`) 与真实局域网物理网卡私网 IP（主动过滤 Meta/Wintun/WSL/Hyper-V/FakeIP `198.18/15` 等虚拟网卡），默认绑定 `<primary-ip>:8787`（端口占用时自动切空闲端口）并将次要私网 IP 绑定到 `extra_listen`，全部 TCP 监听器均启用 `TCP_NODELAY` 与 KeepAlive。严格遵循单人私网红线，未显式传入 `--allow-all-interfaces` 时拒绝绑定 `0.0.0.0` 或 `::`。
3. **统一配对 URI 与局域网快速切换**：`GET /api/v1/pairing` 同时返回主地址 `url` 与全部可达私网地址 `urls[]`；桌面端 **Mobile Pairing QR** 弹窗自动展示 `Tailscale` / `LAN` 一键切换按钮，同 Wi-Fi 下的 Android 手机可直接扫 LAN 二维码实现零代理延迟直连。

---

## 2. 免 TUN 模式 Windows 系统代理自动注入流程

### 为什么彻底消除对 TUN 模式的依赖？
在 Windows 上，许多 CLI / Node / Go 工具默认不读取 Windows 系统代理（WinINET / PAC），导致用户在使用 Clash / Mihomo / v2rayN 时被迫开启全局 TUN 虚拟网卡——而 TUN 模式经常与 **Tailscale / WireGuard 虚拟网卡路由冲突**，还会污染本地回环与内网 SSH/Bridge 流量。

本方案将 **“面向 Google 云端的 `agy` 出站流量”** 与 **“本机/私网 Bridge 控制面流量”** 彻底解耦：

1. **探测与解析层（`agy-bridge/internal/sysproxy/sysproxy_windows.go` & `agy-desktop/src-tauri/src/sysproxy.rs`）**：
   - **优先读取 WinINET 注册表**：零 CGO 直接查询 `HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings` 下的 `ProxyEnable`、`ProxyServer`、`ProxyOverride`、`AutoConfigURL`。兼容单地址（`127.0.0.1:7897`）、分协议格式（`http=127.0.0.1:7897;https=127.0.0.1:7898;socks=127.0.0.1:7891`）及 `<local>` 绕过规则。
   - **回退 WinHTTP PAC / WPAD 动态求值**：当未开启静态 `ProxyEnable` 但启用了 `AutoConfigURL`（PAC 脚本）或 WPAD 自动检测时，调用 `winhttp.dll` 的 `WinHttpGetIEProxyConfigForCurrentUser` 与 `WinHttpGetProxyForUrl`，针对官方端点 `https://daily-cloudcode-pa.googleapis.com` 解析当前有效代理（如 `PROXY 127.0.0.1:7897; DIRECT`）。
   - **四种运行模式**：`system`（Windows 默认，自动跟随系统代理）、`env`（Linux 默认，沿用进程环境）、`manual`（指定 `manual_url` + `manual_no_proxy`）、`direct`（强制直连并清空子进程代理变量）。

2. **官方子进程环境注入**：
   - `sysproxy.Manager.ChildEnv` 为所有由 Bridge 拉起的官方 `agy` 子进程（`agy acp --process-per-session`、沙箱池、`agy -p "/usage"`、`agy -p "/credits"`、`agy mcp`、`agy plugin`、`agy agents`）精准写入大小写双套 `HTTP_PROXY` / `http_proxy`、`HTTPS_PROXY` / `https_proxy`、`ALL_PROXY` / `all_proxy`、`NO_PROXY` / `no_proxy`（强制合并 `localhost,127.0.0.1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,100.64.0.0/10,*.local`，确保代理仅作用于上游 `agy` 云端 API，绝不染指本机与私网地址）。
   - 当用户通过桌面端点击 **Launch Official `agy acp --login`** 时，`desktop_actions.rs` 通过纯函数 `build_agy_login_ps_script` 将当前系统代理转义为单引号安全的 `$env:HTTP_PROXY` / `$env:HTTPS_PROXY` / `$env:NO_PROXY` 赋值，并以 UTF-16LE Base64 `-EncodedCommand` 传给 PowerShell / `wt.exe`——彻底规避 `WindowsTerminal.exe` COM 单实例转发丢失父进程环境变量或误拆分 `;` 参数的 Windows 经典坑。

3. **智能空闲/活跃热重载（Smart Idle/Active Reload）**：
   ```mermaid
   sequenceDiagram
       participant Win as Windows WinINET / PAC
       participant Watch as sysproxy.Manager (3s Watcher)
       participant Srv as agy-bridge Server
       participant Pool as ACP PoolManager (agy.exe)
       participant UI as Desktop / Mobile UI

       Win->>Watch: 用户切换代理节点或开关系统代理
       Watch->>Srv: 检测到 EffectiveProxy 变更
       Srv->>Srv: 更新 quota / ecosystem 下次执行环境
       alt active_turns == 0 (空闲)
           Srv->>Pool: 优雅重启 ACP 池并注入新代理环境
           Srv-->>UI: WS 广播 proxy.updated (reload_pending=false)
       else active_turns > 0 (存在运行中对话)
           Srv->>Srv: 标记 reload_pending=true（不打断生成）
           Srv-->>UI: WS 广播 proxy.updated (reload_pending=true)
           Note over Srv,Pool: 等待当前活跃 Turn 全部结束后自动执行重启
           Srv->>Pool: 自动优雅重启 ACP 池应用新代理
           Srv-->>UI: WS 广播 proxy.updated (reload_pending=false)
       end
   ```

4. **远程控制全链路直连隔离（零系统代理干扰）**：
   - **Windows 桌面端（`agy-desktop/src-tauri/src/bridge_io.rs`）**：所有远程控制 HTTP / 文件上传强制走 `.no_proxy().tcp_nodelay(true).tcp_keepalive(30s)` 直连 `reqwest::Client`，所有 WebSocket 强制走 `tokio_tungstenite::connect_async_with_config(..., true)`（`TCP_NODELAY` 直连 TCP/TLS，完全绕过 WebView2 与 Windows 系统代理）。
   - **Android 手机端（`agy-mobile`）**：`BridgeRestClient`、`BridgeWebSocketClient` 与 `AppContainer` 全链路显式配置 `OkHttpClient.Builder().proxy(Proxy.NO_PROXY)`，彻底防止手机 Wi-Fi 系统代理拦截局域网 / Tailscale 远程控制流量。
   - **Bridge 服务端（`agy-bridge`）**：全部 TCP 监听器封装 `tcpNoDelayListener`（`SetNoDelay(true)` + 30s KeepAlive），确保局域网流式对话与权限审批毫秒级低延迟送达。

---

## 3. Windows 原生安全与系统集成

### 3.1 Windows DPAPI 加密凭证库（`src-tauri/src/vault.rs`）
- **加密原语**：调用 Windows 原生 `CryptProtectData` / `CryptUnprotectData`（`windows-sys`），绑定当前 Windows 登录用户密钥，并附加应用专属熵（`agy-desktop-dpapi-vault-v1`）与 `CRYPTPROTECT_UI_FORBIDDEN` 标志。
- **持久化策略**：密文以原子写（写临时文件 + 重命名）落盘至 `%APPDATA%\agy-desktop\vault.dpapi`，仅存放用户本机/远程 **Bridge Bearer Token**（`agyb_...`），**绝不存放任何 Google OAuth 凭证**。

### 3.2 Windows Job Object 进程树托管（`src-tauri/src/sidecar.rs`）
- 启动 `agy-bridge` Sidecar 后，Rust 立即创建匿名 Windows Job Object（`CreateJobObjectW`），通过 `SetInformationJobObject` 启用 `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`，并将 Sidecar 进程句柄加入 Job（`AssignProcessToJobObject`）。
- 无论用户正常退出托盘、任务管理器强杀，还是应用异常崩溃，Windows 内核会在 Job 句柄关闭时自动终止 `agy-bridge` 及其派生子进程，避免残留僵尸 `agy.exe` 占用端口或内存。

### 3.3 原生 ConPTY 集成终端（`src-tauri/src/pty.rs`）
- 使用 `portable-pty` 调用 Windows 10/11 原生 **ConPTY** 伪终端，按优先级解析 `pwsh.exe` → `powershell.exe` → `cmd.exe`，通过 Tauri 事件 `pty-output` / `pty-exit` 与前端 `@xterm/xterm` + `@xterm/addon-fit` 实时双向通信。
- 所有终端 `cwd` 与桌面操作路径均经过 `security.rs::validate_safe_user_path` 校验，阻断越权或指向 `.gemini` 目录的启动请求。

### 3.4 打包与分发产物（`scripts/build-desktop.ps1`）
- `agy-desktop/src-tauri/build.rs` 在 `release` 构建阶段强制校验真实 `agy-bridge-x86_64-pc-windows-msvc.exe` Sidecar（避免误打包占位文件）。
- `scripts/build-desktop.ps1` 一键完成：Go Sidecar 静态编译 → React/Vite 生产构建 → Tauri v2 Release 与 **NSIS 安装包**（`currentUser` 模式、LZMA 压缩、无需管理员权限）→ 自包含 **Portable ZIP**（`Antigravity.exe` + `agy-bridge.exe` + `README.txt`）→ `SHA256SUMS-desktop.txt`。

---

## 4. 严格 Google Antigravity ToS 合规核验清单

| 合规红线 | 实现与防御机制 | 代码定位 |
| :--- | :--- | :--- |
| **仅调用官方未修改 `agy` 二进制** | 所有 Agent 交互经 `agy acp --process-per-session [--sandbox]`；配额经 `agy -p "/usage"` / `"/credits"`；生态管理经 `agy mcp` / `agy plugin` / `agy agents`；登录经官方 `agy acp --login` | `agy-bridge/internal/acp/`、`internal/ecosystem/`、`internal/server/quota.go`、`agy-desktop/src-tauri/src/desktop_actions.rs` |
| **零接触 `~/.gemini` / `%USERPROFILE%\.gemini`** | Go 与 Rust 双端均实现路径拦截：展开 `~` / `%USERPROFILE%`、剥离 `\\?\` 前缀、解析符号链接/Junction、大小写不敏感匹配并拦截 `.gemini`（含 NTFS `.gemini.` 尾点/空格变体），返回 `403 FORBIDDEN_PATH`；生态接口输出自动过滤敏感路径与凭证 | `agy-bridge/internal/config/config.go`、`internal/fsgit/fs.go`、`agy-desktop/src-tauri/src/security.rs` |
| **如实上报 ACP `clientInfo` 与能力** | `initialize` 固定上报 `clientInfo: {"name":"agy-mobile-bridge","version":"1.0.0"}` 与 `clientCapabilities: {}`，绝不冒充 JetBrains/Zed/Android Studio/Xcode | `agy-bridge/internal/acp/manager.go` |
| **单人私网自用、无原始模型代理** | 默认拒绝 `0.0.0.0` / `::` 监听（除非显式 `--allow-all-interfaces`）；不提供 OpenAI/Gemini 推理转发接口；常量时间 Bearer Token 校验 + Windows DPAPI / Android Keystore 加密存储 | `agy-bridge/internal/config/config.go`、`internal/server/middleware.go`、`agy-desktop/src-tauri/src/vault.rs` |
