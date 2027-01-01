package com.openweb.owc.deployer;

import java.nio.file.Path;
import java.util.List;

import com.openweb.owc.core.lifecycle.Lifecycle;

/**
 * 应用部署器：部署/卸载/重载/状态查询/热部署。
 */
public interface Deployer extends Lifecycle {

    /** 部署一个 WAR 文件或展开目录；失败抛 DeployException 并记录 FAILED 状态。 */
    DeploymentStatus deploy(Path artifact) throws DeployException;

    /** 卸载指定上下文（不存在时无操作）。 */
    void undeploy(String contextPath) throws DeployException;

    /** 重新部署（卸载后重新加载同一制品）。 */
    void reload(String contextPath) throws DeployException;

    /** 启动已部署但处于 STOPPED 的应用（2026-12-25 管理面 start/stop 端点）；已 RUNNING → 幂等。 */
    void start(String contextPath) throws DeployException;

    /** 停止已部署的应用（Context stop，不卸载）；停止后可再次 start。 */
    void stop(String contextPath) throws DeployException;

    DeploymentStatus status(String contextPath);

    List<DeploymentStatus> statuses();

    /** 该上下文当前 WebappClassLoader（未部署返回 null；泄漏测试用）。 */
    ClassLoader classLoader(String contextPath);

    /** 由制品路径推导上下文路径：ROOT.war → ""，app.war → "/app"。 */
    String contextPathOf(Path artifact);
}
