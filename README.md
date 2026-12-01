# AgyMobile

> 通过私有加密网络（Tailscale / WireGuard），在 Android 手机上实时远程控制一台或多台 Ubuntu 服务器上运行的官方 Google Antigravity (`agy acp`) Agent。

## 特性概览

- **实时流式对话**：Markdown + 代码块渲染、可折叠思考过程（Thoughts）、工具调用卡片、执行计划（Plan）与一键中断生成（`session/cancel`）。
- **多服务器与多项目并发**：保存并切换多台 Ubuntu 服务器；按服务端白名单切换项目目录；动态拉取模型、思考强度（`thought_level`）与执行模式（`default` / `accept-edits` / `auto` / `plan`），支持按会话启用 `--sandbox`。
- **断网不中断与分级权限审批**：服务端 SQLite WAL 持久化全局单调事件流（`seq`）支持断线续传；Android 端有活跃任务时拉起 `remoteMessaging` 前台保活服务，切网自动秒级重连；低危操作支持通知栏快捷放行，高危操作（Shell / 删除 / 越界路径 / 未知工具默认 fail-closed）强制跳入 App 审阅完整命令或 Diff 后确认，且永不自动超时拒绝。
- **变更审阅与只读代码浏览**：支持行级红绿 Unified Diff、白名单防符号链接逃逸的只读文件浏览器、`git status` / `git diff` / `git log` 面板，以及图片/文件附件上传。

---

## Google Antigravity ToS 合规说明

本项目严格遵循 [Google Antigravity 服务条款](https://antigravity.google/terms) 与 [ACP 官方文档](https://antigravity.google/docs/ide/extensions/acp)：

1. **仅调用官方未修改二进制**：`agy-bridge` 仅以标准 ACP 客户端身份通过 stdio JSON-RPC 2.0 驱动官方 `agy acp --process-per-session`（及可选 `--sandbox`）。
2. **零接触认证凭证**：服务端与手机端**绝不读取、解析、缓存或转发** `~/.gemini/` 下的任何 Google OAuth Token；登录态完全由用户在宿主机通过官方 `agy` / `agy acp --login` 维护。
3. **如实上报客户端身份**：`initialize` 握手固定上报 `clientInfo: {"name":"agy-mobile-bridge","version":"1.0.0"}` 与 `clientCapabilities: {}`，绝不伪造其他 IDE 身份。
4. **单人私网自用**：不提供 OpenAI/Gemini 模型代理，不对外暴露公网服务，默认拒绝监听 `0.0.0.0`。

---

## 仓库结构

```text
.
├── DESIGN_SPEC.md                      # 完整系统架构与协议设计规格书
├── docs/
│   └── ENVIRONMENT_AND_ACP_PROBE.md    # 宿主机预检与真实 agy acp 线协议抓包记录
├── agy-bridge/                         # Ubuntu 服务端守护进程（Go 1.23+, 单文件静态二进制）
│   ├── cmd/agy-bridge/                 # CLI: serve | pair | doctor | token
│   ├── internal/                       # config, acp, store, permission, fsgit, server, pairing
│   └── deploy/                         # install.sh, agy-bridge.service, config.example.yaml
├── agy-mobile/                         # Android 客户端（Kotlin + Jetpack Compose + Material 3）
├── scripts/
│   ├── build-bridge.sh                 # 本地交叉编译 linux/amd64 与 linux/arm64 + SHA256SUMS
│   └── build-android.sh                # 本地 Android 单元测试与 APK 构建脚本
└── .github/workflows/
    ├── ci.yml                          # PR/Push 自动测试与产物构建
    └── release.yml                     # v* 标签自动发版（Bridge 双架构 + 签名 APK）
```

---

## 快速开始

### 1. 服务端部署（Ubuntu 22.04 / 24.04 LTS）

#### 前置条件
1. 已安装官方 `agy` CLI 并完成登录态缓存（若未登录请先执行 `agy acp --login`）。
2. 已安装并接入私有组网（推荐 [Tailscale](https://tailscale.com/)，通过 `tailscale ip -4` 获取 `100.x.y.z` 私网 IP）。
3. 从源码编译需要 Go 1.23+ 与 Git；若使用预编译二进制则零运行时依赖。

#### 一键安装与启动（无需 root）
```bash
# 从源码编译安装（或传入 --binary ./dist/agy-bridge-linux-amd64 直接安装预编译二进制）
./agy-bridge/deploy/install.sh

# 确保用户退出 SSH 后 systemd 服务持续运行（install.sh 会自动尝试开启）
loginctl enable-linger "$USER"
systemctl --user enable --now agy-bridge
```

> **配置与安全提示**：
> - `install.sh` 会创建 `~/.config/agy-bridge/config.yaml`（强制权限 `0600`）并输出一次性明文 Bearer Token，请妥善保存。
> - 若 `agy` 安装在 `~/.local/bin/agy`（不在默认非登录 `PATH` 中），请确认 `config.yaml` 中的 `agy.binary_path` 为绝对路径。
> - 请在 `config.yaml` 的 `projects` 字段中配置允许远程访问的白名单项目目录，并将 `server.listen` 设为你的 Tailscale 私网 IP（例如 `100.64.0.10:8787`）。未显式传入 `--allow-all-interfaces` 时，服务端会拒绝绑定 `0.0.0.0`。

#### 自检诊断与终端扫码配对
```bash
# 1. 运行预检诊断（检查 agy、登录态、Tailscale、项目目录与 git）
~/.local/bin/agy-bridge doctor --config ~/.config/agy-bridge/config.yaml

# 2. 在终端输出配对二维码（agybridge://v1/pair?...）
~/.local/bin/agy-bridge pair --config ~/.config/agy-bridge/config.yaml
```

查看运行日志：
```bash
journalctl --user -u agy-bridge -f
```

---

### 2. Android 客户端安装与配对

1. **获取 APK**：从 GitHub Releases 下载 `agy-mobile-release.apk`（或本地构建 `dist/agy-mobile-debug.apk`）并安装到 Android 8.0+（推荐 Android 14/15）设备。
2. **接入私网**：确保手机端已开启并连接到同一 Tailscale / WireGuard 网络。
3. **扫码配对**：打开 AgyMobile，点击「添加服务器」扫描终端中 `agy-bridge pair` 打印的二维码（也支持从相册导入二维码图片或手动填写服务器地址与 Token）。App 会自动校验 `GET /api/v1/info` 并使用 Android Keystore（AES-GCM）加密存储 Token。
4. **后台保活设置**：首次配对时请授予通知权限（`POST_NOTIFICATIONS`）；如需锁屏或切网期间稳定接收审批通知，建议在系统设置中将 AgyMobile 设为“不受电池优化限制”。

---

## 本地构建与 CI/CD

### 构建 Ubuntu Bridge 二进制（`linux/amd64` & `linux/arm64`）
```bash
# 可加 --test 先运行 go test -race ./...
./scripts/build-bridge.sh --test
```
产物输出至 `dist/`：
- `dist/agy-bridge-linux-amd64`
- `dist/agy-bridge-linux-arm64`
- `dist/SHA256SUMS`

### 构建 Android APK（需本机安装 JDK 17+ 与 Android SDK 35）
```bash
# 运行 JVM 单元测试并构建 Debug APK（输出至 dist/agy-mobile-debug.apk）
./scripts/build-android.sh debug

# 构建已签名 Release APK（需提供签名环境变量，未设置时自动回退输出 unsigned APK）
export ANDROID_KEYSTORE_PATH=/path/to/release.keystore
export ANDROID_KEYSTORE_PASSWORD=...
export ANDROID_KEY_ALIAS=...
export ANDROID_KEY_PASSWORD=...
./scripts/build-android.sh release
```

### GitHub Actions 自动化
- **CI (`.github/workflows/ci.yml`)**：每次 `push` / `pull_request` 自动运行 Go `go test -race` + 双架构交叉编译，以及 Android JDK 17 单元测试 + Debug APK 构建。
- **Release (`.github/workflows/release.yml`)**：推送 `v*` 标签（或手动 `workflow_dispatch`）时自动生成双架构 Bridge 二进制、统一 `SHA256SUMS` 与签名 Release APK 并发布 GitHub Release。
  - 在仓库 Secrets 中配置 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD` 即可自动产出已签名 `agy-mobile-release.apk`；若未配置，将自动回退发布 `agy-mobile-release-unsigned.apk` 与 `agy-mobile-debug.apk` 并在 Summary 中提示。

---

## 相关文档

- 架构与协议规格书：[DESIGN_SPEC.md](./DESIGN_SPEC.md)
- Phase 0 宿主机环境审计与真实 `agy acp` 线协议样本：[docs/ENVIRONMENT_AND_ACP_PROBE.md](./docs/ENVIRONMENT_AND_ACP_PROBE.md)
