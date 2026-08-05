package com.javaagentharness.scheduler;

import java.time.Instant;
import java.util.Objects;

/**
 * 某个 workDir 上正在执行（或刚被取消）的任务快照，供渠道层展示。
 */
public final class TaskSnapshot {

    private final String workDir;
    private final String ownerId;
    private final String ownerLabel;
    private final String prompt;
    private final Instant startedAt;
    private final int queueDepth;

    public TaskSnapshot(
            String workDir,
            String ownerId,
            String ownerLabel,
            String prompt,
            Instant startedAt,
            int queueDepth) {
        this.workDir = Objects.requireNonNull(workDir, "workDir");
        this.ownerId = ownerId;
        this.ownerLabel = ownerLabel;
        this.prompt = prompt;
        this.startedAt = startedAt;
        this.queueDepth = Math.max(0, queueDepth);
    }

    public String workDir() {
        return workDir;
    }

    public String ownerId() {
        return ownerId;
    }

    public String ownerLabel() {
        return ownerLabel;
    }

    public String prompt() {
        return prompt;
    }

    public Instant startedAt() {
        return startedAt;
    }

    /** 该 workDir 队列中尚在等待的任务数（不含当前执行中）。 */
    public int queueDepth() {
        return queueDepth;
    }
}
