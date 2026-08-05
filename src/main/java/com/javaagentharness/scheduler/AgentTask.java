package com.javaagentharness.scheduler;

import com.javaagentharness.engine.Reporter;

import java.util.Objects;

/**
 * 渠道 Dispatcher 提交给 {@link WorkspaceTaskScheduler} 的一次 Agent 任务。
 * <p>
 * Loop / Engine 不感知调度；调度结果通过 {@link Reporter} 回传给会话。
 */
public final class AgentTask {

    private final String workDir;
    private final String prompt;
    private final String ownerId;
    private final String ownerLabel;
    private final Reporter reporter;
    /** 会话隔离键（如飞书 chatId）；为空时 Engine 回退到 workDir。 */
    private final String sessionId;

    public AgentTask(
            String workDir,
            String prompt,
            String ownerId,
            String ownerLabel,
            Reporter reporter) {
        this(workDir, prompt, ownerId, ownerLabel, reporter, null);
    }

    public AgentTask(
            String workDir,
            String prompt,
            String ownerId,
            String ownerLabel,
            Reporter reporter,
            String sessionId) {
        this.workDir = Objects.requireNonNull(workDir, "workDir");
        this.prompt = Objects.requireNonNull(prompt, "prompt");
        this.ownerId = ownerId == null || ownerId.isBlank() ? "unknown" : ownerId;
        this.ownerLabel = ownerLabel == null || ownerLabel.isBlank() ? this.ownerId : ownerLabel;
        this.reporter = Objects.requireNonNull(reporter, "reporter");
        this.sessionId = sessionId == null || sessionId.isBlank() ? null : sessionId;
    }

    public String workDir() {
        return workDir;
    }

    public String prompt() {
        return prompt;
    }

    public String ownerId() {
        return ownerId;
    }

    public String ownerLabel() {
        return ownerLabel;
    }

    public Reporter reporter() {
        return reporter;
    }

    public String sessionId() {
        return sessionId;
    }
}
