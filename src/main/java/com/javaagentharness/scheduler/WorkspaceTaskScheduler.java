package com.javaagentharness.scheduler;

import com.javaagentharness.context.CancellableRequestContext;
import com.javaagentharness.engine.Loop;
import com.javaagentharness.engine.Session;
import com.javaagentharness.engine.SessionManager;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 按 workDir 归一化分片的任务调度器。
 * <p>
 * 架构：Dispatcher → Scheduler →（每 workDir 单线程）→ Factory 创建的 Loop。
 * Main Loop 不感知队列与互斥；同目录串行、不同目录可并发。
 * <p>
 * 冲突策略见 {@link ConflictPolicy}：运维默认 {@link ConflictPolicy#REJECT_IF_BUSY}，
 * 编码助手可切 {@link ConflictPolicy#QUEUE}。
 */
public final class WorkspaceTaskScheduler {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceTaskScheduler.class);

    private final ConflictPolicy policy;
    private final WorkspaceAgentFactory agentFactory;
    private final ConcurrentHashMap<String, WorkspaceShard> shards = new ConcurrentHashMap<>();

    public WorkspaceTaskScheduler(ConflictPolicy policy, WorkspaceAgentFactory agentFactory) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.agentFactory = Objects.requireNonNull(agentFactory, "agentFactory");
    }

    /** 提交任务；同步返回受理结果，实际执行在对应 workDir 分片线程上。 */
    public SubmitResult submit(AgentTask task) {
        Objects.requireNonNull(task, "task");
        String key = normalizeWorkDir(task.workDir());
        WorkspaceShard shard = shards.computeIfAbsent(key, k -> new WorkspaceShard(k));
        return shard.submit(task);
    }

    /**
     * 请求取消指定 workDir 上当前正在执行的任务。
     *
     * @return 被取消任务的快照；空闲则 empty（QUEUE 模式下排队任务不会被一并清除）
     */
    public Optional<TaskSnapshot> requestCancel(String workDir) {
        WorkspaceShard shard = shards.get(normalizeWorkDir(workDir));
        if (shard == null) {
            return Optional.empty();
        }
        return shard.requestCancel();
    }

    /** 查看指定 workDir 当前执行中的任务。 */
    public Optional<TaskSnapshot> current(String workDir) {
        WorkspaceShard shard = shards.get(normalizeWorkDir(workDir));
        if (shard == null) {
            return Optional.empty();
        }
        return shard.current();
    }

    public ConflictPolicy policy() {
        return policy;
    }

    /** 将路径归一化为绝对、规范化字符串，作为分片键。 */
    public static String normalizeWorkDir(String workDir) {
        Objects.requireNonNull(workDir, "workDir");
        Path path = Paths.get(workDir).toAbsolutePath().normalize();
        return path.toString();
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim().replaceAll("\\s+", " ");
        if (trimmed.length() <= max) {
            return trimmed;
        }
        return trimmed.substring(0, max) + "…";
    }

    private final class WorkspaceShard {

        private final String workDir;
        private final ExecutorService worker;
        private final Object monitor = new Object();
        /** 已提交尚未结束的任务数（含执行中）。 */
        private int inflight;
        private TaskSnapshot running;
        private CancellableRequestContext runningContext;

        WorkspaceShard(String workDir) {
            this.workDir = workDir;
            AtomicInteger seq = new AtomicInteger();
            ThreadFactory factory = r -> {
                Thread t = new Thread(r, "ws-shard-" + shortLabel(workDir) + "-" + seq.incrementAndGet());
                t.setDaemon(true);
                return t;
            };
            this.worker = Executors.newSingleThreadExecutor(factory);
        }

        SubmitResult submit(AgentTask task) {
            String promptPreview = truncate(task.prompt(), 120);
            synchronized (monitor) {
                if (policy == ConflictPolicy.REJECT_IF_BUSY && inflight > 0) {
                    TaskSnapshot busy = running != null
                            ? running
                            : new TaskSnapshot(
                                    workDir,
                                    "unknown",
                                    "unknown",
                                    "(任务切换中)",
                                    Instant.now(),
                                    Math.max(0, inflight - 1));
                    log.warn("[Scheduler] 拒绝任务 workDir={}, owner={}, holder={}",
                            workDir, task.ownerLabel(), busy.ownerLabel());
                    return new SubmitResult.Rejected(busy);
                }

                boolean queued = inflight > 0;
                int depthBefore = Math.max(0, inflight - (running != null ? 1 : 0));
                inflight++;
                TaskSnapshot accepted = new TaskSnapshot(
                        workDir,
                        task.ownerId(),
                        task.ownerLabel(),
                        promptPreview,
                        Instant.now(),
                        queued ? depthBefore : 0);
                worker.execute(() -> execute(task, promptPreview));
                log.info("[Scheduler] 受理任务 workDir={}, owner={}, queued={}, inflight={}",
                        workDir, task.ownerLabel(), queued, inflight);
                return new SubmitResult.Accepted(accepted, queued);
            }
        }

        private void execute(AgentTask task, String promptPreview) {
            CancellableRequestContext context = new CancellableRequestContext();
            TaskSnapshot snapshot = new TaskSnapshot(
                    workDir,
                    task.ownerId(),
                    task.ownerLabel(),
                    promptPreview,
                    Instant.now(),
                    0);

            synchronized (monitor) {
                running = snapshot;
                runningContext = context;
            }

            var reporter = task.reporter();
            try {
                // 绑定渠道 Reporter（飞书 ThreadLocal），供审批 Middleware 推送卡片
                reporter.bind();
                String sessionId = task.sessionId() != null ? task.sessionId() : workDir;
                Session session = SessionManager.GLOBAL.getOrCreate(sessionId, workDir);
                // Factory 按 Session 包 CostTracker，保证飞书账单落到对应用户账本
                Loop engine = agentFactory.create(workDir, session);
                session.append(new Message(Role.USER, task.prompt()));
                log.info("[Scheduler] 开始执行 workDir={}, owner={}, prompt=[{}]",
                        workDir, task.ownerLabel(), promptPreview);
                engine.run(context, session, reporter);
                if (context.isCancelled()) {
                    log.info("[Scheduler] 任务已取消 workDir={}, owner={}", workDir, task.ownerLabel());
                } else {
                    log.info("[Scheduler] 任务结束 workDir={}, owner={}", workDir, task.ownerLabel());
                }
            } catch (Exception e) {
                log.error("[Scheduler] 任务崩溃 workDir={}, owner={}: {}",
                        workDir, task.ownerLabel(), e.getMessage(), e);
                try {
                    reporter.onMessage(context, "❌ Agent 运行崩溃: " + e.getMessage());
                } catch (Exception ignored) {
                    // 渠道回传失败不再次抛出
                }
            } finally {
                reporter.unbind();
                synchronized (monitor) {
                    if (runningContext == context) {
                        running = null;
                        runningContext = null;
                    }
                    inflight = Math.max(0, inflight - 1);
                }
            }
        }

        Optional<TaskSnapshot> requestCancel() {
            synchronized (monitor) {
                if (runningContext == null || running == null) {
                    return Optional.empty();
                }
                runningContext.cancel();
                log.info("[Scheduler] 请求取消 workDir={}, owner={}, prompt=[{}]",
                        workDir, running.ownerLabel(), running.prompt());
                return Optional.of(running);
            }
        }

        Optional<TaskSnapshot> current() {
            synchronized (monitor) {
                if (running == null) {
                    return Optional.empty();
                }
                int queued = Math.max(0, inflight - 1);
                return Optional.of(new TaskSnapshot(
                        running.workDir(),
                        running.ownerId(),
                        running.ownerLabel(),
                        running.prompt(),
                        running.startedAt(),
                        queued));
            }
        }

        private static String shortLabel(String dir) {
            Path p = Paths.get(dir);
            Path name = p.getFileName();
            String label = name != null ? name.toString() : dir;
            return label.replaceAll("[^a-zA-Z0-9._-]", "_");
        }
    }
}
