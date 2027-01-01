package com.openweb.owc.deployer;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 单个应用的部署状态视图（对外可观测）。
 */
public final class DeploymentStatus {

    private final String contextPath;
    private final String sourcePath;
    private final long deployTime;
    private volatile DeploymentState state = DeploymentState.DEPLOYING;
    private volatile String message = "";
    private volatile long updatedAt = System.currentTimeMillis();
    /**
     * 部署期非致命告警（2026-12-26 第三轮 J，如未声明的角色引用；不使部署失败）。
     * 线程安全：部署线程写，管理/测试线程读；每次部署创建新状态对象，重载不会残留旧告警。
     */
    private final List<String> warnings = new CopyOnWriteArrayList<>();

    DeploymentStatus(String contextPath, String sourcePath) {
        this.contextPath = contextPath;
        this.sourcePath = sourcePath;
        this.deployTime = System.currentTimeMillis();
    }

    public String contextPath() {
        return contextPath;
    }

    public String sourcePath() {
        return sourcePath;
    }

    public long deployTime() {
        return deployTime;
    }

    public DeploymentState state() {
        return state;
    }

    public String message() {
        return message;
    }

    public long updatedAt() {
        return updatedAt;
    }

    /** 部署期告警列表（不可变快照；按产生顺序；无告警返回空列表）。 */
    public List<String> warnings() {
        return List.copyOf(warnings);
    }

    void setWarnings(List<String> warnings) {
        this.warnings.clear();
        if (warnings != null && !warnings.isEmpty()) {
            this.warnings.addAll(warnings);
        }
    }

    void setState(DeploymentState state, String message) {
        this.state = state;
        this.message = message == null ? "" : message;
        this.updatedAt = System.currentTimeMillis();
    }

    @Override
    public String toString() {
        return "DeploymentStatus[context=" + contextPath + ", state=" + state + ", message=" + message + ']';
    }
}
