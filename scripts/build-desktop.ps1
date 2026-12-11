<#
.SYNOPSIS
    Builds Tern Desktop for Windows (amd64):
      1. Builds Go `agy-bridge` into `agy-desktop/src-tauri/binaries/agy-bridge-x86_64-pc-windows-msvc.exe`
      2. Builds the React/Vite frontend (`agy-desktop/dist`)
      3. Builds the Tauri v2 Windows release binary & NSIS installer
      4. Packages a self-contained portable ZIP (`dist/agy-desktop-windows-amd64-portable.zip`)
         and copies the NSIS installer into `dist/`

.PARAMETER RunTests
    Run `go test ./...`, `npm test`, and `cargo test` before packaging.

.PARAMETER SkipBridgeBuild
    Reuse an existing `agy-desktop/src-tauri/binaries/agy-bridge-x86_64-pc-windows-msvc.exe`.

.PARAMETER SkipInstaller
    Build the release executable and portable ZIP without running NSIS bundling.

.PARAMETER OutDir
    Destination directory for final artifacts (default: `<repo-root>\dist`).
#>
[CmdletBinding()]
param(
    [switch]$RunTests,
    [switch]$SkipBridgeBuild,
    [switch]$SkipInstaller,
    [string]$OutDir = "",
    [string]$Version = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

function Refresh-ProcessPath {
    $currentParts = @($env:Path -split ";") | Where-Object { $_ -and $_.Trim().Length -gt 0 }
    $machinePath = [Environment]::GetEnvironmentVariable("Path", "Machine")
    $userPath = [Environment]::GetEnvironmentVariable("Path", "User")
    $registryParts = @($machinePath -split ";") + @($userPath -split ";") | Where-Object { $_ -and $_.Trim().Length -gt 0 }

    $seen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)
    $merged = New-Object System.Collections.Generic.List[string]
    foreach ($entry in @($currentParts + $registryParts)) {
        $trimmed = $entry.Trim()
        if ($trimmed.Length -gt 0 -and $seen.Add($trimmed)) {
            $merged.Add($trimmed)
        }
    }
    $cargoBin = Join-Path $env:USERPROFILE ".cargo\bin"
    if ((Test-Path $cargoBin) -and $seen.Add($cargoBin)) {
        $merged.Insert(0, $cargoBin)
    }
    if ($merged.Count -gt 0) {
        $env:Path = ($merged -join ";")
    }
    $portableMsvcEnv = Join-Path $env:LOCALAPPDATA "Programs\MSVC\env.ps1"
    if (Test-Path $portableMsvcEnv) {
        . $portableMsvcEnv
    }
}

function Assert-Tool {
    param([string]$Name, [string]$Hint)
    if (-not (Get-Command $Name -ErrorAction SilentlyContinue)) {
        throw "Required tool '$Name' was not found in PATH. $Hint"
    }
}

Refresh-ProcessPath

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = (Resolve-Path (Join-Path $ScriptDir "..")).Path
$BridgeDir = Join-Path $RepoRoot "agy-bridge"
$DesktopDir = Join-Path $RepoRoot "agy-desktop"
$TauriDir = Join-Path $DesktopDir "src-tauri"
$BinariesDir = Join-Path $TauriDir "binaries"
$SidecarTarget = Join-Path $BinariesDir "agy-bridge-x86_64-pc-windows-msvc.exe"

if ([string]::IsNullOrWhiteSpace($OutDir)) {
    $OutDir = Join-Path $RepoRoot "dist"
}
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$OutDir = (Resolve-Path $OutDir).Path

Assert-Tool -Name "go" -Hint "Install Go 1.23+ first."
Assert-Tool -Name "node" -Hint "Install Node.js 20+ first."
Assert-Tool -Name "npm" -Hint "Install npm first."
Assert-Tool -Name "cargo" -Hint "Install Rust (stable-x86_64-pc-windows-msvc) first."

if ([string]::IsNullOrWhiteSpace($Version)) {
    $Version = $env:VERSION
}
if ([string]::IsNullOrWhiteSpace($Version)) {
    $pkgJsonPath = Join-Path $DesktopDir "package.json"
    if (Test-Path $pkgJsonPath) {
        $pkgMeta = Get-Content -Path $pkgJsonPath -Raw -Encoding UTF8 | ConvertFrom-Json
        if (-not [string]::IsNullOrWhiteSpace($pkgMeta.version)) {
            $Version = $pkgMeta.version
        }
    }
}
if ([string]::IsNullOrWhiteSpace($Version)) {
    $Version = "dev"
}
$BridgeVersion = $Version.Trim().TrimStart("v")
$BridgeLdFlags = "-s -w -X agy-bridge/internal/server.BridgeVersion=$BridgeVersion"

Write-Host "=== Tern Windows Desktop Build ===" -ForegroundColor Cyan
Write-Host "Repo root : $RepoRoot"
Write-Host "Out dir   : $OutDir"
Write-Host "Version   : $BridgeVersion"
Write-Host "Go        : $(go version)"
Write-Host "Rust      : $(rustc --version)"
Write-Host "Node      : $(node --version)"

# ------------------------------------------------------------------------------
# Step 1: Build Go agy-bridge sidecar for windows/amd64
# ------------------------------------------------------------------------------
New-Item -ItemType Directory -Force -Path $BinariesDir | Out-Null

if (-not $SkipBridgeBuild) {
    Write-Host "`n[1/5] Building agy-bridge sidecar (windows/amd64)..." -ForegroundColor Yellow
    Push-Location $BridgeDir
    try {
        if ($RunTests) {
            Write-Host "  Running Go vet & tests..."
            & go vet ./...
            if ($LASTEXITCODE -ne 0) { throw "go vet failed with exit code $LASTEXITCODE" }
            & go test ./...
            if ($LASTEXITCODE -ne 0) { throw "go test failed with exit code $LASTEXITCODE" }
        }
        $prevCgo = $env:CGO_ENABLED
        $prevGoos = $env:GOOS
        $prevGoarch = $env:GOARCH
        try {
            $env:CGO_ENABLED = "0"
            $env:GOOS = "windows"
            $env:GOARCH = "amd64"
            & go build -trimpath -ldflags="$BridgeLdFlags" -o $SidecarTarget ./cmd/agy-bridge
            if ($LASTEXITCODE -ne 0) { throw "go build agy-bridge failed with exit code $LASTEXITCODE" }
        } finally {
            $env:CGO_ENABLED = $prevCgo
            $env:GOOS = $prevGoos
            $env:GOARCH = $prevGoarch
        }
    } finally {
        Pop-Location
    }
} else {
    Write-Host "`n[1/5] Skipping agy-bridge build (-SkipBridgeBuild)..." -ForegroundColor Yellow
}

if (-not (Test-Path $SidecarTarget)) {
    throw "Expected agy-bridge sidecar binary not found at $SidecarTarget"
}
$sidecarSize = (Get-Item $SidecarTarget).Length
if ($sidecarSize -lt 1048576) {
    throw "Sidecar binary at $SidecarTarget is suspiciously small ($sidecarSize bytes); refusing to bundle."
}
Write-Host ("  Sidecar ready: {0} ({1:N2} MB)" -f $SidecarTarget, ($sidecarSize / 1MB))

# ------------------------------------------------------------------------------
# Step 2: Build Desktop React/Vite frontend
# ------------------------------------------------------------------------------
Write-Host "`n[2/5] Building Tern Desktop frontend..." -ForegroundColor Yellow
Push-Location $DesktopDir
try {
    if (-not (Test-Path (Join-Path $DesktopDir "package.json"))) {
        throw "agy-desktop/package.json not found."
    }
    if (-not (Test-Path (Join-Path $DesktopDir "node_modules"))) {
        if (Test-Path (Join-Path $DesktopDir "package-lock.json")) {
            & npm ci
        } else {
            & npm install
        }
        if ($LASTEXITCODE -ne 0) { throw "npm install failed with exit code $LASTEXITCODE" }
    }
    if ($RunTests) {
        Write-Host "  Running frontend unit tests..."
        & npm test
        if ($LASTEXITCODE -ne 0) { throw "npm test failed with exit code $LASTEXITCODE" }
    }
    & npm run build
    if ($LASTEXITCODE -ne 0) { throw "npm run build failed with exit code $LASTEXITCODE" }
    if (-not (Test-Path (Join-Path $DesktopDir "dist\index.html"))) {
        throw "Frontend build succeeded but agy-desktop/dist/index.html is missing."
    }
} finally {
    Pop-Location
}

# ------------------------------------------------------------------------------
# Step 3: Optional Rust unit tests + Tauri v2 Release / NSIS Installer Build
# ------------------------------------------------------------------------------
if ($RunTests) {
    Write-Host "`n[3a/5] Running Rust backend unit tests (cargo test)..." -ForegroundColor Yellow
    Push-Location $TauriDir
    try {
        & cargo test
        if ($LASTEXITCODE -ne 0) { throw "cargo test failed with exit code $LASTEXITCODE" }
    } finally {
        Pop-Location
    }
}

$NsisDir = Join-Path $TauriDir "target\release\bundle\nsis"
if (-not $SkipInstaller -and (Test-Path $NsisDir)) {
    Get-ChildItem -Path $NsisDir -Filter "*-setup.exe" -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue
}

Write-Host "`n[3/5] Building Tauri v2 Windows release application..." -ForegroundColor Yellow
Push-Location $DesktopDir
try {
    $localTauri = Join-Path $DesktopDir "node_modules\.bin\tauri.cmd"
    $tauriArgs = if ($SkipInstaller) {
        @("build", "--no-bundle")
    } else {
        @("build", "--bundles", "nsis")
    }

    if (Test-Path $localTauri) {
        & $localTauri @tauriArgs
    } elseif (Get-Command "cargo-tauri" -ErrorAction SilentlyContinue) {
        & cargo tauri @tauriArgs
    } else {
        & npx --yes @tauri-apps/cli@2 @tauriArgs
    }
    if ($LASTEXITCODE -ne 0) { throw "Tauri build failed with exit code $LASTEXITCODE" }
} finally {
    Pop-Location
}

# ------------------------------------------------------------------------------
# Step 4: Copy NSIS installer into dist/
# ------------------------------------------------------------------------------
$BuiltArtifacts = New-Object System.Collections.Generic.List[string]

if (-not $SkipInstaller) {
    Write-Host "`n[4/5] Collecting NSIS installer into $OutDir..." -ForegroundColor Yellow
    $Installers = @(Get-ChildItem -Path $NsisDir -Filter "*-setup.exe" -ErrorAction SilentlyContinue)
    if ($Installers.Count -ne 1) {
        $names = ($Installers | ForEach-Object { $_.Name }) -join ", "
        throw "Expected exactly 1 NSIS setup executable in $NsisDir, found $($Installers.Count) ($names)."
    }
    Get-ChildItem -Path $OutDir -Filter "*-setup.exe" -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue
    foreach ($inst in $Installers) {
        $dest = Join-Path $OutDir $inst.Name
        Copy-Item -Path $inst.FullName -Destination $dest -Force
        $BuiltArtifacts.Add($dest)
        Write-Host ("  Copied NSIS installer: {0} ({1:N2} MB)" -f $dest, ($inst.Length / 1MB))
    }
} else {
    Write-Host "`n[4/5] Skipping NSIS installer collection (-SkipInstaller)..." -ForegroundColor Yellow
}

# ------------------------------------------------------------------------------
# Step 5: Package self-contained portable ZIP
# ------------------------------------------------------------------------------
Write-Host "`n[5/5] Packaging portable Windows ZIP..." -ForegroundColor Yellow
$ReleaseDir = Join-Path $TauriDir "target\release"
$MainExeCandidates = @(
    (Join-Path $ReleaseDir "Tern.exe"),
    (Join-Path $ReleaseDir "Antigravity.exe"),
    (Join-Path $ReleaseDir "agy-desktop.exe")
)
$MainExe = $MainExeCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $MainExe) {
    throw "Built desktop executable not found in $ReleaseDir"
}

$PortableZip = Join-Path $OutDir "agy-desktop-windows-amd64-portable.zip"
$StagingRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("agy-desktop-portable-" + [System.Guid]::NewGuid().ToString("N"))
$StagingDir = Join-Path $StagingRoot "Tern"

try {
    New-Item -ItemType Directory -Force -Path $StagingDir | Out-Null
    Copy-Item -Path $MainExe -Destination (Join-Path $StagingDir "Tern.exe") -Force
    Copy-Item -Path $SidecarTarget -Destination (Join-Path $StagingDir "agy-bridge.exe") -Force

    # Copy WebView2Loader.dll if emitted alongside release binary
    $wv2Dll = Join-Path $ReleaseDir "WebView2Loader.dll"
    if (Test-Path $wv2Dll) {
        Copy-Item -Path $wv2Dll -Destination (Join-Path $StagingDir "WebView2Loader.dll") -Force
    }

    $PortableReadme = @'
Tern Desktop (Windows amd64 Portable)
=====================================

1. Ensure official Google Antigravity CLI (`agy`) is installed and signed in
   (or click "Launch Official agy acp --login" inside the app).
2. Double-click `Tern.exe` to launch.
3. Configuration and DPAPI-encrypted tokens are stored in:
   %APPDATA%\agy-desktop\

Note: Keep `agy-bridge.exe` in the same folder as `Tern.exe`.
'@
    Set-Content -Path (Join-Path $StagingDir "README.txt") -Value $PortableReadme -Encoding UTF8

    if (Test-Path $PortableZip) {
        Remove-Item -Path $PortableZip -Force
    }
    Compress-Archive -Path $StagingDir -DestinationPath $PortableZip -CompressionLevel Optimal -Force
    $BuiltArtifacts.Add($PortableZip)
    $zipSize = (Get-Item $PortableZip).Length
    Write-Host ("  Created portable ZIP: {0} ({1:N2} MB)" -f $PortableZip, ($zipSize / 1MB))
} finally {
    if (Test-Path $StagingRoot) {
        Remove-Item -Path $StagingRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# Write desktop SHA-256 checksums (UTF-8 without BOM, LF endings for sha256sum compatibility)
$ChecksumFile = Join-Path $OutDir "SHA256SUMS-desktop.txt"
$HashLines = foreach ($artifact in $BuiltArtifacts) {
    $hash = (Get-FileHash -Path $artifact -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $(Split-Path -Leaf $artifact)"
}
[System.IO.File]::WriteAllText($ChecksumFile, ($HashLines -join "`n") + "`n", (New-Object System.Text.UTF8Encoding($false)))

Write-Host "`n=== Build Complete ===" -ForegroundColor Green
foreach ($artifact in $BuiltArtifacts) {
    Write-Host "  - $artifact"
}
Write-Host "  - $ChecksumFile"
