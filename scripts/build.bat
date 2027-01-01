@echo off
rem OWC 统一构建脚本（Windows）：定位环境 + mvn clean verify
call "%~dp0setup-env.bat" || exit /b 1
cd /d "%~dp0.."
echo == OWC build: mvn clean verify %* ==
mvn clean verify %*
exit /b %ERRORLEVEL%
