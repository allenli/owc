package com.openweb.owc.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openweb.owc.bootstrap.OwcServer;
import com.openweb.owc.bootstrap.OwcServerBuilder;
import com.openweb.owc.container.StandardContext;

/**
 * 2026-12-26 第四轮：{@link jakarta.servlet.ServletContext#declareRoles(String...)} 程序化声明桥接。
 *
 * <p>此前 {@code ApplicationContextImpl.declaredRoles} 只写入自身列表、从未被读取 → 程序化
 * {@code ServletContext.declareRoles()} 不生效（{@code @DeclareRoles} 注解路径已走
 * {@code StandardContext.addSecurityRole}）。修复后两者进入同一 {@code securityRoles()} /
 * {@code securityRoleSet()}（{@code SecurityContext.declaredRoles} 的来源）。</p>
 */
class DeclaredRolesProgrammaticIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void servletContextDeclareRolesPropagatesToContextSecurityRoles() throws Exception {
        OwcServer server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .port(0)
                .managementDisabled()
                .webapp(ctx -> ctx.declareRoles("auditor", "**"))
                .start();
        try {
            StandardContext ctx = server.servletContainer().context();
            assertThat(ctx).isNotNull();
            assertThat(ctx.securityRoles()).contains("auditor", "**");
        } finally {
            server.stop();
        }
    }

    @Test
    void declareRolesAfterFreezeStillRejected() throws Exception {
        OwcServer server = OwcServerBuilder.create()
                .baseDir(tempDir)
                .port(0)
                .managementDisabled()
                .webapp(ctx -> ctx.declareRoles("auditor"))
                .start();
        try {
            StandardContext ctx = server.servletContainer().context();
            assertThat(ctx).isNotNull();
            assertThat(ctx.securityRoles()).contains("auditor");
            // 初始化（freeze）后调用仍按规范抛 IllegalStateException（既有语义不变）
            try {
                ctx.servletContext().declareRoles("late-role");
                org.junit.jupiter.api.Assertions.fail("expected IllegalStateException");
            } catch (IllegalStateException expected) {
                // ok
            }
            assertThat(ctx.securityRoles()).doesNotContain("late-role");
        } finally {
            server.stop();
        }
    }
}
