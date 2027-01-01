# OWC 开发环境定位脚本（Windows PowerShell）
# 用法: . .\scripts\setup-env.ps1
$ErrorActionPreference = "Stop"
$WS_ROOT = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path

function Test-Java21([string]$Home) {
    $java = Join-Path $Home "bin\java.exe"
    if (-not (Test-Path $java)) { return $false }
    $v = & $java -version 2>&1
    return ($v -join "`n") -match '"21\.'
}

$script:JAVA_HOME = $null
$candidates = @()
if ($env:OWC_JAVA_HOME) { $candidates += $env:OWC_JAVA_HOME }
if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
$candidates += Get-ChildItem -Path (Join-Path $WS_ROOT ".owc-tools") -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -like "jdk-21*" } | ForEach-Object { $_.FullName }
$candidates += Get-ChildItem -Path (Join-Path (Split-Path $WS_ROOT -Parent) ".owc-tools") -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -like "jdk-21*" } | ForEach-Object { $_.FullName }
$candidates += Get-ChildItem -Path (Join-Path $WS_ROOT ".owc-tools") -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -like "jdk-21*" } | ForEach-Object { Join-Path $_.FullName "Contents\Home" }
$candidates += Get-ChildItem -Path (Join-Path (Split-Path $WS_ROOT -Parent) ".owc-tools") -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -like "jdk-21*" } | ForEach-Object { Join-Path $_.FullName "Contents\Home" }
if (Test-Path "$env:ProgramFiles\Eclipse Adoptium") {
    $candidates += Get-ChildItem -Path "$env:ProgramFiles\Eclipse Adoptium" -Directory -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -like "jdk-21*" } | ForEach-Object { $_.FullName }
}
foreach ($c in $candidates) {
    if ($c -and (Test-Java21 $c)) { $script:JAVA_HOME = $c; break }
}
if (-not $script:JAVA_HOME) {
    Write-Error "未找到 JDK 21。请安装 Temurin 21（https://adoptium.net/）并设置 OWC_JAVA_HOME。"
}

$script:MAVEN_HOME = $null
$mvnCandidates = @()
if ($env:OWC_MAVEN_HOME) { $mvnCandidates += $env:OWC_MAVEN_HOME }
if ($env:MAVEN_HOME) { $mvnCandidates += $env:MAVEN_HOME }
$mvnCandidates += Get-ChildItem -Path (Join-Path $WS_ROOT ".owc-tools") -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -like "apache-maven-*" } | ForEach-Object { $_.FullName }
$mvnCandidates += Get-ChildItem -Path (Join-Path (Split-Path $WS_ROOT -Parent) ".owc-tools") -Directory -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -like "apache-maven-*" } | ForEach-Object { $_.FullName }
foreach ($c in $mvnCandidates) {
    if ($c -and (Test-Path (Join-Path $c "bin\mvn.cmd"))) { $script:MAVEN_HOME = $c; break }
}
if (-not $script:MAVEN_HOME) {
    Write-Error "未找到 Maven 3.9+。请安装（https://maven.apache.org/）并设置 OWC_MAVEN_HOME。"
}

$env:JAVA_HOME = $script:JAVA_HOME
$env:MAVEN_HOME = $script:MAVEN_HOME
$env:PATH = "$($script:JAVA_HOME)\bin;$($script:MAVEN_HOME)\bin;$env:PATH"
Write-Host "OWC env ready: JAVA_HOME=$($script:JAVA_HOME)"
Write-Host "                MAVEN_HOME=$($script:MAVEN_HOME)"
