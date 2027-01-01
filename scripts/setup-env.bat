@echo off
rem OWC 开发环境定位脚本（Windows cmd）
rem 用法: call scripts\setup-env.bat
setlocal enabledelayedexpansion

set "WS_ROOT=%~dp0.."

rem 探测 JDK 21
set "JAVA_FOUND="
if defined OWC_JAVA_HOME if exist "%OWC_JAVA_HOME%\bin\java.exe" (
  "%OWC_JAVA_HOME%\bin\java.exe" -version 2>&1 | findstr /C:"\"21." >nul && set "JAVA_HOME=%OWC_JAVA_HOME%" && set "JAVA_FOUND=1"
)
if not defined JAVA_FOUND if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" (
  "%JAVA_HOME%\bin\java.exe" -version 2>&1 | findstr /C:"\"21." >nul && set "JAVA_FOUND=1"
)
if not defined JAVA_FOUND (
  for /d %%d in ("%WS_ROOT%\..\.owc-tools\jdk-21*" "%WS_ROOT%\.owc-tools\jdk-21*") do (
    if exist "%%d\bin\java.exe" (
      "%%d\bin\java.exe" -version 2>&1 | findstr /C:"\"21." >nul && set "JAVA_HOME=%%d" && set "JAVA_FOUND=1"
    )
  )
)
if not defined JAVA_FOUND if exist "%ProgramFiles%\Eclipse Adoptium\jdk-21*" (
  for /d %%d in ("%ProgramFiles%\Eclipse Adoptium\jdk-21*") do set "JAVA_HOME=%%d" && set "JAVA_FOUND=1"
)
if not defined JAVA_FOUND (
  echo ERROR: 未找到 JDK 21。请安装 Temurin 21（https://adoptium.net/）并设置 OWC_JAVA_HOME。
  exit /b 1
)

rem 探测 Maven
set "MVN_FOUND="
if defined OWC_MAVEN_HOME if exist "%OWC_MAVEN_HOME%\bin\mvn.cmd" set "MAVEN_HOME=%OWC_MAVEN_HOME%" && set "MVN_FOUND=1"
if not defined MVN_FOUND if defined MAVEN_HOME if exist "%MAVEN_HOME%\bin\mvn.cmd" set "MVN_FOUND=1"
if not defined MVN_FOUND (
  for /d %%d in ("%WS_ROOT%\..\.owc-tools\apache-maven-*" "%WS_ROOT%\.owc-tools\apache-maven-*") do (
    if exist "%%d\bin\mvn.cmd" set "MAVEN_HOME=%%d" && set "MVN_FOUND=1"
  )
)
if not defined MVN_FOUND (
  echo ERROR: 未找到 Maven 3.9+。请安装（https://maven.apache.org/）并设置 OWC_MAVEN_HOME。
  exit /b 1
)

set "PATH=%JAVA_HOME%\bin;%MAVEN_HOME%\bin;%PATH%"
echo OWC env ready: JAVA_HOME=%JAVA_HOME%
echo                 MAVEN_HOME=%MAVEN_HOME%
endlocal & set "JAVA_HOME=%JAVA_HOME%" & set "MAVEN_HOME=%MAVEN_HOME%" & set "PATH=%PATH%"
