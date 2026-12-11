<#
.SYNOPSIS
Cross-compiles agy-bridge for linux/amd64, linux/arm64, and windows/amd64 with SHA256SUMS.

.EXAMPLE
  .\scripts\build-bridge.ps1
  .\scripts\build-bridge.ps1 -Test -OutDir .\dist
#>
[CmdletBinding()]
param(
    [switch]$Test,
    [string]$OutDir = "",
    [string]$Version = "",
    [switch]$WindowsOnly
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Resolve-Path (Join-Path $ScriptDir "..")
$BridgeDir = Join-Path $RepoRoot "agy-bridge"
if ([string]::IsNullOrWhiteSpace($OutDir)) {
    $OutDir = Join-Path $RepoRoot "dist"
}

if (-not (Get-Command go -ErrorAction SilentlyContinue)) {
    $fallbackGoBin = Join-Path $env:LOCALAPPDATA "Programs\Go\bin"
    if (Test-Path (Join-Path $fallbackGoBin "go.exe")) {
        $env:Path = "$fallbackGoBin;$env:Path"
    } else {
        throw "Go toolchain not found in PATH. Install Go 1.23+ first."
    }
}

if (-not (Test-Path (Join-Path $BridgeDir "go.mod"))) {
    throw "agy-bridge/go.mod not found at $BridgeDir"
}

$GoVer = (& go env GOVERSION).Trim()
if ([string]::IsNullOrWhiteSpace($Version)) {
    $Version = $env:VERSION
}
if ([string]::IsNullOrWhiteSpace($Version)) {
    $gitVer = (& git -C $RepoRoot describe --tags --exact-match 2>$null)
    if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($gitVer)) {
        $gitVer = (& git -C $RepoRoot rev-parse --short HEAD 2>$null)
    }
    if ($LASTEXITCODE -eq 0 -and -not [string]::IsNullOrWhiteSpace($gitVer)) {
        $Version = ($gitVer | Select-Object -First 1).Trim()
    } else {
        $Version = "dev"
    }
}
$BridgeVersion = $Version.Trim().TrimStart("v")
$LdFlags = "-s -w -X agy-bridge/internal/server.BridgeVersion=$BridgeVersion"
Write-Host "Using Go: $GoVer (BridgeVersion=$BridgeVersion)"

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$OutDir = (Resolve-Path $OutDir).Path

Push-Location $BridgeDir
try {
    if ($Test) {
        Write-Host "[1/3] Running Go vet & unit tests..."
        & go vet ./...
        if ($LASTEXITCODE -ne 0) { throw "go vet failed with exit code $LASTEXITCODE" }
        & go test -timeout 180s ./...
        if ($LASTEXITCODE -ne 0) { throw "go test failed with exit code $LASTEXITCODE" }
    }

    $Targets = if ($WindowsOnly) {
        @(@{ GOOS = "windows"; GOARCH = "amd64"; File = "agy-bridge-windows-amd64.exe" })
    } else {
        @(
            @{ GOOS = "linux";   GOARCH = "amd64"; File = "agy-bridge-linux-amd64" },
            @{ GOOS = "linux";   GOARCH = "arm64"; File = "agy-bridge-linux-arm64" },
            @{ GOOS = "windows"; GOARCH = "amd64"; File = "agy-bridge-windows-amd64.exe" }
        )
    }

    Write-Host "[2/3] Cross-compiling agy-bridge (CGO_ENABLED=0)..."
    $BuiltFiles = @()
    foreach ($t in $Targets) {
        $outPath = Join-Path $OutDir $t.File
        Write-Host ("Building {0}/{1} -> {2}" -f $t.GOOS, $t.GOARCH, $outPath)
        $prevCGO = $env:CGO_ENABLED
        $prevGOOS = $env:GOOS
        $prevGOARCH = $env:GOARCH
        try {
            $env:CGO_ENABLED = "0"
            $env:GOOS = $t.GOOS
            $env:GOARCH = $t.GOARCH
            & go build -trimpath -ldflags="$LdFlags" -o $outPath ./cmd/agy-bridge
            if ($LASTEXITCODE -ne 0) {
                throw ("go build failed for {0}/{1} (exit {2})" -f $t.GOOS, $t.GOARCH, $LASTEXITCODE)
            }
        } finally {
            $env:CGO_ENABLED = $prevCGO
            $env:GOOS = $prevGOOS
            $env:GOARCH = $prevGOARCH
        }
        $BuiltFiles += $t.File
    }

    Write-Host "[3/3] Generating SHA256SUMS..."
    $sumLines = @()
    foreach ($f in $BuiltFiles) {
        $fullPath = Join-Path $OutDir $f
        $hash = (Get-FileHash -Path $fullPath -Algorithm SHA256).Hash.ToLowerInvariant()
        $sumLines += ("{0}  {1}" -f $hash, $f)
    }
    $sumsPath = Join-Path $OutDir "SHA256SUMS"
    [System.IO.File]::WriteAllText($sumsPath, ($sumLines -join "`n") + "`n", (New-Object System.Text.UTF8Encoding($false)))

    foreach ($line in $sumLines) {
        Write-Host "  $line"
    }
    Get-ChildItem -Path ($BuiltFiles | ForEach-Object { Join-Path $OutDir $_ }) | Format-Table Name, Length, LastWriteTime -AutoSize
    Write-Host "Done. Artifacts written to $OutDir"
} finally {
    Pop-Location
}
