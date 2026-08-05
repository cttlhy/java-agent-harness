package com.javaagentharness.scheduler;

import com.javaagentharness.engine.Loop;
import com.javaagentharness.engine.Session;

/**
 * 按已归一化的 workDir 创建（或复用）绑定了该目录工具集的 Agent 引擎。
 * <p>
 * Scheduler 负责分片与互斥；Factory 按 Session 组装引擎（含费用追踪账本绑定）。
 */
@FunctionalInterface
public interface WorkspaceAgentFactory {

    /**
     * @param workDir 任务工作区
     * @param session 当前会话（用于 CostTracker 累加账单；可为 null，则不记账）
     */
    Loop create(String workDir, Session session);
}
