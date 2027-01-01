@echo off
rem OWC CLI launcher for Windows (health/status/apps/deploy/reload/undeploy/shutdown/check/user-add/init/jspc/waf/version)
setlocal
rem Runtime: bundled runtime\bin\java.exe (default) > OWC_JAVA_HOME > JAVA_HOME > java on PATH.
set "JAVA_BIN="
if defined OWC_JAVA_HOME if exist "%OWC_JAVA_HOME%\bin\java.exe" set "JAVA_BIN=%OWC_JAVA_HOME%\bin\java.exe"
if not defined JAVA_BIN if exist "%~dp0..\runtime\bin\java.exe" set "JAVA_BIN=%~dp0..\runtime\bin\java.exe"
if not defined JAVA_BIN if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_BIN=%JAVA_HOME%\bin\java.exe"
if not defined JAVA_BIN set "JAVA_BIN=java"
rem Match POSIX/.deb/.pkg/RPM wrappers: chdir to OWC_HOME (--baseDir defaults to cwd; needed by user-add/check/waf)
rem init resolves its default target / --dir relative paths against the caller's cwd (-Dowc.cwd before chdir).
rem IMPORTANT: never name this helper variable OWC_*: OWC treats every OWC_* environment variable as a
rem config override (fail-fast on unknown keys); an exported OWC_CALLER_CWD would break `owc check`/start.
set "CALLER_CWD=%CD%"
cd /d "%~dp0.." || exit /b 1
"%JAVA_BIN%" %JAVA_OPTS% -Dowc.home="%CD%" -Dowc.cwd="%CALLER_CWD%" -cp "%~dp0..\lib\*" com.openweb.owc.cli.CliMain %*
exit /b %ERRORLEVEL%
