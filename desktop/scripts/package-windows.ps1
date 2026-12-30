# Packages the Windows desktop app: server jar -> bundled JRE -> electron-builder NSIS (or unpacked dir).
# Usage (from desktop/):
#   $env:MAVEN_CMD = 'C:\path\to\mvn.cmd'   # optional; defaults to 'mvn' on PATH
#   npm.cmd run package:win                 # NSIS installer + dist/win-unpacked
#   npm.cmd run package:dir                 # unpacked directory only (no NSIS)
# ASCII-only on purpose: Windows PowerShell 5.1 reads BOM-less scripts as ANSI.
param(
  [switch]$SkipServerBuild,
  [switch]$SkipJre,
  [switch]$DirOnly
)

$ErrorActionPreference = 'Stop'
$desktopDir = Split-Path -Parent $PSScriptRoot
$repoRoot = Split-Path -Parent $desktopDir
$serverDir = Join-Path $repoRoot 'server'
$serverJar = Join-Path $serverDir 'target\briefing-server-0.1.0.jar'
$fixturesDir = Join-Path $repoRoot 'data\fixtures'
$promptsDir = Join-Path $repoRoot 'prompts'
$jreDir = Join-Path $desktopDir 'build\jre'
$javaExe = Join-Path $jreDir 'bin\java.exe'
$iconPath = Join-Path $desktopDir 'assets\icon.ico'
$iconPngPath = Join-Path $desktopDir 'assets\icon.png'

# ---------------------------------------------------------------------------
# 1. Build backend jar (or require an existing one)
# ---------------------------------------------------------------------------
if (-not $SkipServerBuild) {
  $mavenCommand = if ($env:MAVEN_CMD) { $env:MAVEN_CMD } else { 'mvn' }
  $maven = Get-Command $mavenCommand -ErrorAction SilentlyContinue
  if (-not $maven) {
    throw "Maven command '$mavenCommand' not found. Set `$env:MAVEN_CMD to a Maven executable (for example mvn.cmd), or pass -SkipServerBuild when '$serverJar' already exists."
  }
  Write-Host "[1/4] Building server jar with $mavenCommand ..."
  Push-Location $serverDir
  try {
    & $maven.Source -B '-Dmaven.test.skip=true' package
    if ($LASTEXITCODE -ne 0) {
      throw "Maven build failed with exit code $LASTEXITCODE. Check the server/ build and try again."
    }
  } finally {
    Pop-Location
  }
} else {
  Write-Host "[1/4] Skipping server build (-SkipServerBuild)."
}
if (-not (Test-Path $serverJar)) {
  throw "Server jar not found: $serverJar. Build the server first or rerun without -SkipServerBuild."
}

# ---------------------------------------------------------------------------
# 2. Build bundled JRE and prepare icon
# ---------------------------------------------------------------------------
if (-not $SkipJre) {
  Write-Host "[2/4] Building bundled JRE with jlink ..."
  & (Join-Path $PSScriptRoot 'build-jre.ps1') -OutputDir $jreDir
} else {
  Write-Host "[2/4] Skipping JRE build (-SkipJre)."
}
if (-not (Test-Path $javaExe)) {
  throw "Bundled JRE not found: $javaExe. Run scripts/build-jre.ps1 first."
}
if (-not (Test-Path $iconPath)) {
  if (Test-Path $iconPngPath) {
    Write-Host "Generating assets/icon.ico from assets/icon.png ..."
    & (Join-Path $PSScriptRoot 'generate-ico.ps1')
  } else {
    throw "Application icon not found: $iconPath (and source PNG missing: $iconPngPath)."
  }
}
if (-not (Test-Path $iconPath)) {
  throw "Application icon not found: $iconPath."
}

foreach ($required in @(
  $serverJar,
  (Join-Path $fixturesDir 'briefing-latest.json'),
  (Join-Path $promptsDir 'morning.txt'),
  $javaExe,
  $iconPath
)) {
  if (-not (Test-Path $required)) {
    throw "Required packaging input is missing: $required"
  }
}

# ---------------------------------------------------------------------------
# 3. Run electron-builder
# ---------------------------------------------------------------------------
$npxCommand = Get-Command 'npx.cmd' -ErrorAction SilentlyContinue
if (-not $npxCommand) { $npxCommand = Get-Command 'npx' -ErrorAction SilentlyContinue }
if (-not $npxCommand) {
  throw "npx not found on PATH. Run this script through 'npm.cmd run package:win' (npm puts its node directory on PATH), or add Node.js to PATH."
}
if (-not (Test-Path (Join-Path $desktopDir 'node_modules\electron-builder'))) {
  throw "electron-builder is not installed. Run 'npm.cmd install' in desktop/ first."
}

$previousCsc = $env:CSC_IDENTITY_AUTO_DISCOVERY
$env:CSC_IDENTITY_AUTO_DISCOVERY = 'false'
Push-Location $desktopDir
try {
  if ($DirOnly) {
    Write-Host "[3/4] Running electron-builder (unpacked directory only) ..."
    & $npxCommand.Source electron-builder --win --x64 --dir --publish never
  } else {
    Write-Host "[3/4] Running electron-builder (NSIS installer + unpacked directory) ..."
    & $npxCommand.Source electron-builder --win nsis --x64 --publish never
  }
  if ($LASTEXITCODE -ne 0) {
    throw "electron-builder failed with exit code $LASTEXITCODE. If downloading Electron/NSIS binaries failed, set ELECTRON_MIRROR and/or ELECTRON_BUILDER_BINARIES_MIRROR to a reachable mirror and retry."
  }
} finally {
  Pop-Location
  if ($null -eq $previousCsc) {
    Remove-Item Env:\CSC_IDENTITY_AUTO_DISCOVERY -ErrorAction SilentlyContinue
  } else {
    $env:CSC_IDENTITY_AUTO_DISCOVERY = $previousCsc
  }
}

# ---------------------------------------------------------------------------
# 4. Verify outputs
# ---------------------------------------------------------------------------
Write-Host "[4/4] Verifying packaged output ..."
$distDir = Join-Path $desktopDir 'dist'
$unpackedDir = Join-Path $distDir 'win-unpacked'
$requiredOutputs = @(
  'AI-Briefing.exe',
  'resources\app.asar',
  'resources\server\briefing-server-0.1.0.jar',
  'resources\data\fixtures\briefing-latest.json',
  'resources\prompts\morning.txt',
  'resources\jre\bin\java.exe'
)
foreach ($rel in $requiredOutputs) {
  $full = Join-Path $unpackedDir $rel
  if (-not (Test-Path $full)) {
    throw "Packaged output is missing: $full"
  }
}
Write-Host "Unpacked app: $unpackedDir ($([math]::Round((Get-ChildItem -Recurse -File $unpackedDir | Measure-Object -Property Length -Sum).Sum / 1MB, 1)) MB)"

if (-not $DirOnly) {
  $pkg = Get-Content (Join-Path $desktopDir 'package.json') -Raw -Encoding UTF8 | ConvertFrom-Json
  $setup = Join-Path $distDir ("AI-Briefing-Setup-" + $pkg.version + ".exe")
  if (-not (Test-Path $setup)) {
    throw "NSIS installer not found: $setup"
  }
  Write-Host "Installer: $setup ($([math]::Round((Get-Item $setup).Length / 1MB, 1)) MB)"
}

Write-Host "Packaging completed successfully."
