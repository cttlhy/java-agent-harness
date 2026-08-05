package com.javaagentharness.collab;

import com.javaagentharness.scheduler.WorkspaceTaskScheduler;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按 workDir 缓存 {@link Blackboard}，与 Registry / Scheduler 分片键一致。
 * <p>
 * 黑板落盘到 {@code workDir/.harness/board/<topic>.jsonl}。
 */
public final class BlackboardStore {

    private static final ConcurrentHashMap<String, Blackboard> BY_WORKDIR = new ConcurrentHashMap<>();

    private BlackboardStore() {
    }

    public static Blackboard forWorkDir(String workDir) {
        Objects.requireNonNull(workDir, "workDir");
        String key = WorkspaceTaskScheduler.normalizeWorkDir(workDir);
        return BY_WORKDIR.computeIfAbsent(key, k -> {
            Path boardDir = Path.of(workDir).toAbsolutePath().normalize()
                    .resolve(".harness")
                    .resolve("board");
            return new Blackboard(boardDir);
        });
    }

    /** 测试用：清空全部黑板。 */
    public static void clearAll() {
        BY_WORKDIR.clear();
    }
}
