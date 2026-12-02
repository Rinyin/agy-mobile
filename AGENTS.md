# Repository Guidelines (`AGENTS.md`)

This document defines mandatory compliance rules, workflow conventions, architecture overview, and build/test commands for all contributors and AI coding agents working in this repository (`agy-bridge` + `agy-desktop` + `agy-mobile`).

---

## 1. Mandatory Google Antigravity ToS Compliance Rule

> **CRITICAL — MANDATORY PRE-COMMIT GATE**
> Every code, protocol, configuration, or architecture change **MUST** be verified not to violate the [Google Antigravity Terms of Service](https://antigravity.google/terms) and [Official ACP Documentation](https://antigravity.google/docs/ide/extensions/acp) before committing.
> 修改代码、协议、配置或架构时，**务必确认不会违反 Google Antigravity ToS**；如存在任何违规风险，必须立即停止并改用合规方案。

### Four Non-Negotiable Red Lines (All Platforms)

1. **Unmodified Official `agy` Binary Only**
   - Invoke **only** the unmodified official `agy` binary through standard ACP stdio JSON-RPC 2.0 (`agy acp --process-per-session [--sandbox] [--app-data-dir <dir>]`) and official CLI subcommands (`agy -p "/usage"`, `agy -p "/credits"`, `agy mcp`, `agy plugin`, `agy agents`, `agy acp --login`).
   - Never patch, reverse-engineer, bypass, or replace the official Antigravity runtime or its built-in permission/auth enforcement.
2. **Zero Access to Authentication Credentials**
   - Never read, parse, cache, list, watch, or forward anything under `~/.gemini/` or `%USERPROFILE%\.gemini\`, nor touch any Google OAuth tokens or credential files.
   - Maintain strict path-blocking guards across Go (`agy-bridge/internal/config/`, `agy-bridge/internal/fsgit/`) and Rust (`agy-desktop/src-tauri/src/security.rs`) that resolve `~` / `%USERPROFILE%`, strip `\\?\` prefixes, evaluate symlinks and NTFS junctions, and case-insensitively reject `.gemini` including NTFS trailing-dot/space variants (e.g., `.gemini.`).
   - Authentication state is owned exclusively by the official `agy` runtime (via user-run `agy` / `agy acp --login`).
3. **Honest Client Identity**
   - Report `clientInfo` honestly during ACP `initialize` (currently `{"name":"agy-mobile-bridge","version":"1.0.0"}` with `clientCapabilities: {}`).
   - Never spoof `JetBrains`, `Zed`, `Android Studio`, `Xcode`, or any other official IDE/client identity.
4. **Single-User Private-Network Self-Use**
   - Never expose an OpenAI- or Gemini-compatible raw model inference proxy, never drive an external agent loop off Antigravity entitlements, and never build multi-user pooling/reselling features.
   - Never default-bind `0.0.0.0` or `::` (binding all interfaces is rejected unless the user explicitly passes `--allow-all-interfaces`). Keep listeners scoped to loopback / Tailscale / WireGuard / private LAN with constant-time Bearer Token verification.

---

## 2. Git Branching & Release Workflow

> 非紧急的修改必须先在开发分支（`dev`）开发，等积累了足够的修改并验证通过后再合并到 `main` 发版。

- **Default development branch (`dev`)**: All non-urgent changes (features, improvements, refactors, docs, non-critical bug fixes) **must** be developed and tested on `dev` first.
- **Avoid direct non-urgent commits to `main`**: Only merge `dev` into `main` and cut a release (`v*` tag via `.github/workflows/release.yml`) once sufficient changes have accumulated and tests/CI are green.
- **Urgent hotfixes**: Direct fixes on `main` are reserved strictly for urgent production issues and must be merged back into `dev` promptly so branches do not diverge.

---

## 3. Repository Architecture

```text
.
├── agy-bridge/    # Cross-platform Go 1.23+ daemon (Linux amd64/arm64, Windows amd64)
├── agy-desktop/   # Windows desktop app (Tauri v2 + React 19/Vite/Zustand + Rust)
├── agy-mobile/    # Android client (Kotlin + Jetpack Compose + Material 3)
├── docs/          # WINDOWS_ARCHITECTURE.md, ENVIRONMENT_AND_ACP_PROBE.md
├── scripts/       # build-bridge.{sh,ps1}, build-desktop.ps1, build-android.sh
└── DESIGN_SPEC.md # Full v1 + v2 system architecture and protocol specification
```

### Component Summary

- **`agy-bridge` (Go 1.23+, pure Go / zero CGO)**
  - `cmd/agy-bridge/`: CLI entrypoints (`serve`, `pair`, `doctor`, `token`).
  - `internal/acp/`: Official `agy acp` stdio JSON-RPC 2.0 pool manager (`standard`, lazy `sandbox`, optional extra `--app-data-dir` pools).
  - `internal/store/`: Pure-Go SQLite WAL (`modernc.org/sqlite`) for session metadata, monotonic `seq` event log (disconnect resume), pending permissions, and TTL-cleaned attachments.
  - `internal/permission/`: Risk classifier (fail-closed `high` risk for shell/delete/sensitive/unknown tools; no auto-timeout) and idempotent response handling.
  - `internal/fsgit/`: Read-only directory tree, file preview, and `git status`/`diff`/`log` strictly confined to whitelisted project roots.
  - `internal/sysproxy/`: No-TUN Windows WinINET/WinHTTP PAC proxy detection (`system`/`env`/`manual`/`direct`), child-env injection for `agy`, and active-turn-safe reload.
  - `internal/ecosystem/` & `internal/server/`: HTTP REST + WebSocket (`/api/v1`) gateway, dual-listener support (`127.0.0.1` local + private-network remote), pairing/token rotation, and official `agy mcp`/`plugin`/`agents`/`usage`/`credits` CLI wrappers.
- **`agy-desktop` (Tauri v2 + React 19 + TypeScript + Rust)**
  - `src/`: React 19 + Vite + Zustand + Tailwind v4 workbench UI, API/IPC adapters, and Vitest unit tests.
  - `src-tauri/`: Rust host managing the bundled `agy-bridge` sidecar under a Windows Job Object (`JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`), DPAPI token vault (`vault.rs`), ConPTY terminal (`pty.rs`), `.no_proxy()` direct HTTP/WS bridge I/O (`bridge_io.rs`), WinINET/WinHTTP proxy detection (`sysproxy.rs`), path security (`security.rs`), and official `agy acp --login` launcher (`desktop_actions.rs`).
- **`agy-mobile` (Android Kotlin + Jetpack Compose + Material 3)**
  - Multi-server remote control over Tailscale/WireGuard/LAN using OkHttp with `Proxy.NO_PROXY`, Room local cache, Android Keystore AES-GCM token storage, `remoteMessaging` foreground monitor service, tiered permission notifications, streaming Markdown/Diff/Files/Git views, plus Ecosystem, Slash Command, and Proxy Status sheets.

### Key Engineering Guardrails

- **Dynamic ACP Options**: Never hardcode model, thinking-intensity, or mode lists—always drive UI and defaults from `configOptions` / `modes` returned by `agy acp`, with graceful fallback if a saved option is unavailable.
- **No-TUN Proxy Separation**: Bridge control traffic (`agy-desktop` Rust `reqwest`/WebSocket and `agy-mobile` OkHttp) must stay `.no_proxy()` / `Proxy.NO_PROXY`; system proxy variables are injected only into official `agy` child processes.
- **Non-Destructive Upgrades**: Keep SQLite (`agy-bridge`) and Room (`agy-mobile`) schema migrations additive/idempotent—never wipe user servers, sessions, or settings on upgrade.

---

## 4. Build & Test Commands

### `agy-bridge` (Go 1.23+)

```bash
# Linux / macOS: vet & run race-enabled unit tests
cd agy-bridge
go vet ./...
go test -race -timeout 180s ./...

# Cross-compile linux/amd64, linux/arm64, windows/amd64 into dist/
./scripts/build-bridge.sh
```

```powershell
# Windows PowerShell: vet & run native unit tests
cd agy-bridge
go vet ./...
go test -timeout 180s ./...

# Cross-compile with tests & SHA256SUMS into dist/
.\scripts\build-bridge.ps1 -Test
```

### `agy-desktop` (Tauri v2 + React + Rust, Windows)

Requires Go 1.23+, Node.js 22+, Rust `stable-x86_64-pc-windows-msvc`, and VS C++ Build Tools / Windows SDK.

```powershell
# Frontend unit tests (Vitest) & TypeScript/Vite production build
cd agy-desktop
npm test
npm run build

# Rust backend unit tests
cd agy-desktop\src-tauri
cargo test

# Full Windows test + sidecar + NSIS installer + Portable ZIP -> dist/
.\scripts\build-desktop.ps1 -RunTests
```

### `agy-mobile` (Android Kotlin + Compose)

Requires JDK 17 and Android SDK 35.

```powershell
# Windows PowerShell: JVM unit tests & Debug APK
cd agy-mobile
.\gradlew.bat --no-daemon testDebugUnitTest assembleDebug
```

```bash
# Linux / macOS: JVM unit tests & Debug APK (copies to dist/agy-mobile-debug.apk)
./scripts/build-android.sh debug
# Or invoke Gradle directly:
cd agy-mobile && ./gradlew --no-daemon testDebugUnitTest assembleDebug
```
