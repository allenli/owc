/**
 * owc-cli：命令行管理模块。
 *
 * <p>通过 JDK HttpClient 访问管理 API（默认 127.0.0.1:9080，token 认证）。
 * 仅依赖 owc-core 与 owc-security（owc check 复用 SecurityChecklist），不依赖容器内部实现。</p>
 *
 * <p>实现状态（2026-12-26 第五轮校正）：`owc-cli` 提供 version/help/check/health/status/apps/deploy/reload/
 * undeploy/shutdown、waf、jspc、user-add 等管理命令；进程生命周期（start/stop/restart/status）与日志查看由
 * `bin/owc` / `owc.ps1` 启动脚本负责（不在本模块），`init` 无需单独命令（首次启动自动建目录/默认配置）。</p>
 */
package com.openweb.owc.cli;
