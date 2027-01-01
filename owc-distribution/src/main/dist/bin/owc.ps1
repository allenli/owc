# OWC launcher / service helper for Windows (PowerShell 5.1+)
#
# Usage:  owc.ps1 <run|start|stop|restart|status|check|init|version|runtime|help> [options...]
#   run      Foreground run (Ctrl+C graceful; used by service wrappers)
#   start    Background start (PID -> server.pidFile, default logs\owc.pid)
#   stop     Stop: with OWC_TOKEN set -> graceful via management API (shutdown); else Stop-Process (force kill on Windows)
#   restart  stop + start
#   status   exit 0 = running, 3 = not running
#   check    owc-cli check --baseDir $OWC_HOME
#   init     owc-cli init (scaffold a Maven WAR project)
#   version  print version
#   runtime  print resolved Java runtime (bundled/external) + java -version
param(
  [Parameter(Position = 0)][string]$Command = "run",
  [Parameter(ValueFromRemainingArguments = $true)][string[]]$Rest = @()
)
$ErrorActionPreference = "Stop"
$OwcHome = if ($env:OWC_HOME) { $env:OWC_HOME } else { Split-Path -Parent $PSScriptRoot }
# Runtime resolution: bundled runtime\bin\java.exe (default, no JDK/JAVA_HOME needed) >
# OWC_JAVA_HOME (explicit override) > JAVA_HOME > "java" on PATH (compat for non-bundled builds).
$java = $null
if ($env:OWC_JAVA_HOME) {
  $c = Join-Path $env:OWC_JAVA_HOME "bin\java.exe"
  if (Test-Path $c) { $java = $c }
}
if (-not $java) {
  $c = Join-Path $OwcHome "runtime\bin\java.exe"
  if (Test-Path $c) { $java = $c }
}
if (-not $java -and $env:JAVA_HOME) {
  $c = Join-Path $env:JAVA_HOME "bin\java.exe"
  if (Test-Path $c) { $java = $c }
}
if (-not $java) { $java = "java" }
$mainClass = "com.openweb.owc.bootstrap.Bootstrap"

# 2026-12-26 第五轮：server.pidFile（server.json；相对 OWC_HOME 或绝对路径；默认 logs\owc.pid）。
# --config FILE（start/stop/status/restart 均可传；相对路径先按 OWC_HOME 再按当前目录）指定配置。
function Resolve-PidFile([string[]]$Arguments) {
  $default = Join-Path $OwcHome "logs\owc.pid"
  $cfg = Join-Path $OwcHome "conf\server.json"
  for ($i = 0; $i -lt $Arguments.Count; $i++) {
    $a = $Arguments[$i]
    if ($a -eq "--config") {
      if (($i + 1) -lt $Arguments.Count) { $cfg = $Arguments[$i + 1]; $i++ }
    } elseif ($a -like "--config=*") {
      $cfg = $a.Substring(9)
    }
  }
  if (-not [System.IO.Path]::IsPathRooted($cfg)) {
    $inHome = Join-Path $OwcHome $cfg
    if (Test-Path $inHome) { $cfg = $inHome } else { $cfg = Join-Path (Get-Location) $cfg }
  }
  if (Test-Path $cfg) {
    try {
      $j = Get-Content -Path $cfg -Raw -Encoding UTF8 | ConvertFrom-Json
      if ($j.server -and $j.server.pidFile) {
        $p = [string]$j.server.pidFile
        if ($p) {
          if ([System.IO.Path]::IsPathRooted($p)) { return $p }
          return (Join-Path $OwcHome $p)
        }
      }
    } catch { }
  }
  return $default
}
$pidFile = Resolve-PidFile @($Rest)
# 2026-12-26 第五轮：记录上次 start 实际写入的 PID 文件路径（server.pidFile 改动后、重启前仍能 stop/status 到旧实例）
$pidPointer = Join-Path $OwcHome "logs\owc.pid.path"
$logFile = Join-Path $OwcHome "logs\owc.log"
$consoleFile = Join-Path $OwcHome "logs\console.out"
$consoleErrFile = Join-Path $OwcHome "logs\console.err"
$javaOpts = @()
if ($env:JAVA_OPTS) { $javaOpts = $env:JAVA_OPTS -split '\s+' | Where-Object { $_ -ne "" } }

function Get-RunningPid {
  if (Test-Path $pidFile) {
    $existing = (Get-Content $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    if ($existing) {
      $p = Get-Process -Id ([int]$existing) -ErrorAction SilentlyContinue
      if ($p) { return [int]$existing }
    }
  }
  if (Test-Path $pidPointer) {
    $pf = (Get-Content $pidPointer -ErrorAction SilentlyContinue | Select-Object -First 1)
    if ($pf -and ($pf -ne $pidFile) -and (Test-Path $pf)) {
      $existing = (Get-Content $pf -ErrorAction SilentlyContinue | Select-Object -First 1)
      if ($existing) {
        $p = Get-Process -Id ([int]$existing) -ErrorAction SilentlyContinue
        if ($p) { return [int]$existing }
      }
    }
  }
  return $null
}

function Clear-PidFiles {
  Remove-Item $pidFile -ErrorAction SilentlyContinue
  if (Test-Path $pidPointer) {
    $pf = (Get-Content $pidPointer -ErrorAction SilentlyContinue | Select-Object -First 1)
    if ($pf) { Remove-Item -Path $pf -ErrorAction SilentlyContinue }
    Remove-Item $pidPointer -ErrorAction SilentlyContinue
  }
}

switch ($Command) {
  "run" {
    Set-Location $OwcHome
    & $java @javaOpts "-Dowc.home=$OwcHome" -cp "$OwcHome\lib\*" $mainClass --baseDir $OwcHome @Rest
    exit $LASTEXITCODE
  }
  "start" {
    $pidDir = Split-Path -Parent $pidFile
    if ($pidDir) { New-Item -ItemType Directory -Force -Path $pidDir | Out-Null }
    $running = Get-RunningPid
    if ($running) { Write-Output "owc: already running (pid $running)"; exit 0 }
    Set-Location $OwcHome
    $argsList = @()
    $argsList += $javaOpts
    $argsList += @("-Dowc.home=$OwcHome")
    $argsList += @("-cp", "$OwcHome\lib\*", $mainClass, "--baseDir", $OwcHome)
    $argsList += $Rest
    # NOTE: Start-Process rejects -RedirectStandardOutput and -RedirectStandardError pointing at the
    # SAME file (Windows: InvalidOperationException "RedirectStandardOutput and RedirectStandardError
    # are the same") -> use two separate files (console.out / console.err).
    $proc = Start-Process -FilePath $java -ArgumentList $argsList -WorkingDirectory $OwcHome `
      -RedirectStandardOutput $consoleFile -RedirectStandardError $consoleErrFile -PassThru -WindowStyle Hidden
    Set-Content -Path $pidFile -Value $proc.Id -Encoding Ascii
    Set-Content -Path $pidPointer -Value $pidFile -Encoding Ascii
    Write-Output "owc: started (pid $($proc.Id))"
    if ($env:SSH_CONNECTION -or $env:SSH_CLIENT) {
      Write-Output "owc: note: started inside an SSH session; Windows OpenSSH may stop child processes when the session closes. For a persistent service use a Windows Service / Scheduled Task (see conf\service\windows\owc-service.xml)."
    }
    exit 0
  }
  "stop" {
    $running = Get-RunningPid
    if (-not $running) { Write-Output "owc: not running"; Clear-PidFiles; exit 0 }
    # Windows has no SIGTERM: when OWC_TOKEN is provided, stop gracefully through the management API
    # (POST /api/v1/server/shutdown -> JVM shutdown hook runs: undeploy, stop transport, destroy).
    if ($env:OWC_TOKEN) {
      & (Join-Path $OwcHome "bin\owc-cli.bat") shutdown --token $env:OWC_TOKEN | Out-Null
      $i = 0
      while ((Get-Process -Id $running -ErrorAction SilentlyContinue) -and $i -lt 120) { Start-Sleep -Milliseconds 500; $i++ }
      if (-not (Get-Process -Id $running -ErrorAction SilentlyContinue)) {
        Clear-PidFiles
        Write-Output "owc: stopped (graceful, management API)"
        exit 0
      }
      Write-Output "owc: graceful shutdown did not complete; falling back to process termination"
    }
    Stop-Process -Id $running -ErrorAction SilentlyContinue
    $i = 0
    while ((Get-Process -Id $running -ErrorAction SilentlyContinue) -and $i -lt 120) { Start-Sleep -Milliseconds 500; $i++ }
    if (Get-Process -Id $running -ErrorAction SilentlyContinue) {
      Write-Output "owc: did not stop within 60s; forcing"
      Stop-Process -Id $running -Force -ErrorAction SilentlyContinue
    }
    Clear-PidFiles
    Write-Output "owc: stopped"
    exit 0
  }
  "restart" {
    & $PSCommandPath stop @Rest
    & $PSCommandPath start @Rest
    exit $LASTEXITCODE
  }
  "status" {
    $running = Get-RunningPid
    if ($running) { Write-Output "owc: running (pid $running, home $OwcHome)"; exit 0 }
    Write-Output "owc: not running"
    exit 3
  }
  "check" {
    & (Join-Path $OwcHome "bin\owc-cli.bat") check --baseDir $OwcHome @Rest
    exit $LASTEXITCODE
  }
  "init" {
    & (Join-Path $OwcHome "bin\owc-cli.bat") init @Rest
    exit $LASTEXITCODE
  }
  "version" {
    $vf = Join-Path $OwcHome "VERSION"
    if (Test-Path $vf) { Get-Content $vf | Select-Object -First 1 } else { Write-Output "OWC (unknown version)" }
    exit 0
  }
  "runtime" {
    Write-Output "java: $java"
    $bundled = Join-Path $OwcHome "runtime\bin\java.exe"
    if ($java -eq $bundled) { Write-Output "runtime: bundled ($OwcHome\runtime)" } else { Write-Output "runtime: external ($java)" }
    # Do NOT redirect native stderr with 2>&1 here: under $ErrorActionPreference=Stop PowerShell 5.1
    # turns redirected stderr into a terminating error (making 'runtime' exit non-zero).
    & $java -version
    exit 0
  }
  default {
    Write-Output "Usage: owc.ps1 <run|start|stop|restart|status|check|init|version|runtime> [options]"
    exit 2
  }
}
