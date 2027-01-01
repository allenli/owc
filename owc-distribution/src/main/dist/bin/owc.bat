@echo off
rem OWC launcher for Windows: delegates to owc.ps1 (PowerShell 5.1+).
rem Usage: owc.bat <run|start|stop|restart|status|check|init|version> [options]
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0owc.ps1" %*
exit /b %ERRORLEVEL%
