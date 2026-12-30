# Builds a trimmed Windows Java runtime (JRE) with jlink for the bundled Spring Boot backend.
# Usage: powershell -NoProfile -ExecutionPolicy Bypass -File scripts/build-jre.ps1
# ASCII-only on purpose: Windows PowerShell 5.1 reads BOM-less scripts as ANSI.
param(
  [string]$OutputDir = '',
  [string]$JlinkPath = '',
  [string]$Modules = ''
)

$ErrorActionPreference = 'Stop'
$desktopDir = Split-Path -Parent $PSScriptRoot
if (-not $OutputDir) { $OutputDir = Join-Path $desktopDir 'build\jre' }

if (-not $JlinkPath) {
  if ($env:JAVA_HOME) {
    $candidate = Join-Path $env:JAVA_HOME 'bin\jlink.exe'
    if (Test-Path $candidate) { $JlinkPath = $candidate }
  }
  if (-not $JlinkPath) {
    $cmd = Get-Command 'jlink.exe' -ErrorAction SilentlyContinue
    if (-not $cmd) { $cmd = Get-Command 'jlink' -ErrorAction SilentlyContinue }
    if ($cmd) { $JlinkPath = $cmd.Source }
  }
}
if (-not $JlinkPath -or -not (Test-Path $JlinkPath)) {
  throw "jlink not found. Install JDK 21+ (tested with Amazon Corretto 26) and set JAVA_HOME or add jlink to PATH."
}

if (-not $Modules) {
  # Spring Boot 3.4 + Tomcat + SQLite JDBC + HikariCP + Flyway + Jackson + Logback + java.net.http TLS + zh_CN locale.
  $Modules = @(
    'java.base',
    'java.sql',
    'java.naming',
    'java.management',
    'java.instrument',
    'java.logging',
    'java.xml',
    'java.desktop',
    'java.net.http',
    'java.security.jgss',
    'java.security.sasl',
    'jdk.unsupported',
    'jdk.crypto.ec',
    'jdk.zipfs',
    'jdk.localedata',
    'jdk.charsets',
    'jdk.naming.dns'
  ) -join ','
}

if (Test-Path $OutputDir) {
  Write-Host "Cleaning old JRE: $OutputDir"
  Remove-Item -Recurse -Force $OutputDir
}
$parent = Split-Path -Parent $OutputDir
if ($parent -and -not (Test-Path $parent)) {
  New-Item -ItemType Directory -Force -Path $parent | Out-Null
}

Write-Host "Building JRE with $JlinkPath"
Write-Host "Modules: $Modules"
$commonArgs = @('--add-modules', $Modules, '--strip-debug', '--no-header-files', '--no-man-pages', '--output', $OutputDir)
& $JlinkPath @commonArgs '--compress=zip-6'
if ($LASTEXITCODE -ne 0) {
  Write-Host "jlink with --compress=zip-6 failed (exit $LASTEXITCODE); retrying without compression..."
  if (Test-Path $OutputDir) { Remove-Item -Recurse -Force $OutputDir }
  & $JlinkPath @commonArgs
  if ($LASTEXITCODE -ne 0) {
    throw "jlink failed with exit code $LASTEXITCODE."
  }
}

$javaExe = Join-Path $OutputDir 'bin\java.exe'
if (-not (Test-Path $javaExe)) {
  throw "jlink finished but expected runtime was not created: $javaExe"
}
$totalBytes = (Get-ChildItem -Recurse -File $OutputDir | Measure-Object -Property Length -Sum).Sum
$sizeMb = [math]::Round($totalBytes / 1MB, 1)
Write-Host "JRE created: $OutputDir ($sizeMb MB)"
Write-Host "Bundled java: $javaExe"
