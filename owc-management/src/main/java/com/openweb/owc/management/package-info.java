/**
 * owc-management：管理控制模块（REST 管理面）。
 *
 * <p>安全强制：默认绑定 127.0.0.1、token/mTLS 认证、RBAC（viewer/operator/admin）、
 * 全量审计、限流；响应不得包含密钥/口令/会话 ID（docs/security/threat-model.md 第 4 节）。</p>
 *
 * <p>实现状态：Phase 6 部分交付（ManagementServer/ManagementAdapter/ManagementConfig/ManagementContext/
 * AuditLogger/RateLimiter/LoginGuard：health/status/metrics/applications/audit/shutdown）。</p>
 */
package com.openweb.owc.management;
