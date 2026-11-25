package com.javaagentharness.engine;

import com.javaagentharness.memory.ModelProfile;
import com.javaagentharness.memory.SessionStore;
import com.javaagentharness.memory.TokenMeter;
import com.javaagentharness.memory.WorkingMemory;
import com.javaagentharness.schema.Message;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 代表一次持续的人机交互过程，维护该会话的完整历史。
 * <p>
 * 磁盘以 JSONL 为权威存档。{@code history} 只留最近 {@link #MEMORY_SOFT_LIMIT} 条；
 * {@code transcript} 在本进程内保留完整序列，供选窗和稳定前缀索引，避免每轮重读 JSONL。
 * 会话被 {@link SessionManager} 淘汰后，这份缓存随之释放，下次从磁盘恢复。
 */
public class Session {

    /** 内存中最多保留的历史条数；更早的消息仍在磁盘 JSONL 中。 */
    public static final int MEMORY_SOFT_LIMIT = 200;

    private final String id;
    /** 该会话绑定的物理工作区（已归一化） */
    private final String workDir;
    private final boolean persist;
    private final Instant createdAt;
    private Instant updatedAt;

    /** 该 Session 累计消耗的 Prompt Token */
    private int totalPromptTokens;
    /** 该 Session 累计消耗的 Completion Token */
    private int totalCompletionTokens;
    /** 该 Session 累计费用（美元估算，与 {@link com.javaagentharness.observability.CostTracker} 价目表一致） */
    private double totalCostUsd;

    /** 近期消息，超过 {@link #MEMORY_SOFT_LIMIT} 时从头部丢掉。 */
    private final List<Message> history = new ArrayList<>();
    /** 本进程内的完整消息序列，与 JSONL 同步增长，不随 history 裁切。 */
    private final List<Message> transcript = new ArrayList<>();
    /** 内存历史是否已从头部裁掉过（更早消息仍在 transcript / JSONL 中）。 */
    private boolean memoryTrimmed;
    /** 读写锁，防止并发读写历史时发生 Data Race */
    private final ReadWriteLock lock = new ReentrantReadWriteLock();

    public Session(String id, String workDir) {
        this(id, workDir, List.of(), true);
    }

    public Session(String id, String workDir, List<Message> initialHistory, boolean persist) {
        this.id = id;
        this.workDir = workDir;
        this.persist = persist;
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
        if (initialHistory != null && !initialHistory.isEmpty()) {
            transcript.addAll(initialHistory);
            history.addAll(initialHistory);
            trimMemoryLocked();
        }
    }

    public String getId() {
        return id;
    }

    public String getWorkDir() {
        return workDir;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        lock.readLock().lock();
        try {
            return updatedAt;
        } finally {
            lock.readLock().unlock();
        }
    }

    /** 刷新活跃时间（用于 SessionManager TTL 淘汰）。 */
    public void touch() {
        lock.writeLock().lock();
        try {
            updatedAt = Instant.now();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 累加本 Session 的 Token / 费用账单（供外部 Tracker 调用）。
     */
    public void recordUsage(int promptTokens, int completionTokens, double costUsd) {
        lock.writeLock().lock();
        try {
            totalPromptTokens += promptTokens;
            totalCompletionTokens += completionTokens;
            totalCostUsd += costUsd;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public int getTotalPromptTokens() {
        lock.readLock().lock();
        try {
            return totalPromptTokens;
        } finally {
            lock.readLock().unlock();
        }
    }

    public int getTotalCompletionTokens() {
        lock.readLock().lock();
        try {
            return totalCompletionTokens;
        } finally {
            lock.readLock().unlock();
        }
    }

    public double getTotalCostUsd() {
        lock.readLock().lock();
        try {
            return totalCostUsd;
        } finally {
            lock.readLock().unlock();
        }
    }

    /** 线程安全地向 Session 中追加消息，并按需持久化。 */
    public void append(Message... msgs) {
        if (msgs == null || msgs.length == 0) {
            return;
        }
        append(Arrays.asList(msgs));
    }

    public void append(List<Message> msgs) {
        if (msgs == null || msgs.isEmpty()) {
            return;
        }
        List<Message> batch = List.copyOf(msgs);
        lock.writeLock().lock();
        try {
            transcript.addAll(batch);
            history.addAll(batch);
            updatedAt = Instant.now();
            trimMemoryLocked();
            if (persist) {
                SessionStore.append(workDir, id, batch);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 按 token 预算选取短期工作记忆（默认预算见 {@link WorkingMemory}）。
     */
    public List<Message> getWorkingMemory() {
        return getWorkingMemory(
                WorkingMemory.DEFAULT_TOKEN_BUDGET,
                WorkingMemory.DEFAULT_MAX_MESSAGES);
    }

    /**
     * @param tokenBudget  token 预算；{@code <= 0} 时不限制 token
     * @param maxMessages  最多消息条数；{@code <= 0} 时不限制条数
     */
    public List<Message> getWorkingMemory(int tokenBudget, int maxMessages) {
        lock.readLock().lock();
        try {
            int budget = tokenBudget <= 0 ? Integer.MAX_VALUE : tokenBudget;
            int maxMsg = maxMessages <= 0 ? Integer.MAX_VALUE : maxMessages;
            TokenMeter meter = new TokenMeter(ModelProfile.defaults());
            return WorkingMemory.select(historyForWindowLocked(), budget, maxMsg, meter);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * 与 {@link #getWorkingMemory(int, int)} 相同，但使用指定 {@link TokenMeter} 估算 token。
     */
    public List<Message> getWorkingMemory(int tokenBudget, int maxMessages, TokenMeter meter) {
        Objects.requireNonNull(meter, "meter");
        lock.readLock().lock();
        try {
            int budget = tokenBudget <= 0 ? Integer.MAX_VALUE : tokenBudget;
            int maxMsg = maxMessages <= 0 ? Integer.MAX_VALUE : maxMessages;
            return WorkingMemory.select(historyForWindowLocked(), budget, maxMsg, meter);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * @deprecated 请使用 {@link #getWorkingMemory(int, int)}（按 token 预算）。
     *             本方法将 {@code limit} 视为最大消息条数，token 不设限。
     */
    @Deprecated
    public List<Message> getWorkingMemory(int limit) {
        if (limit <= 0) {
            return getWorkingMemory(Integer.MAX_VALUE, Integer.MAX_VALUE);
        }
        return getWorkingMemory(Integer.MAX_VALUE, limit);
    }

    /** 当前内存中的历史条数（测试/运维用）。 */
    public int memorySize() {
        lock.readLock().lock();
        try {
            return history.size();
        } finally {
            lock.readLock().unlock();
        }
    }

    /** 线程安全地返回当前可用于上下文装配的历史快照（裁切后走进程内完整序列）。 */
    public List<Message> snapshotHistory() {
        lock.readLock().lock();
        try {
            return List.copyOf(historyForWindowLocked());
        } finally {
            lock.readLock().unlock();
        }
    }

    /** 内存历史末条；空则 {@code null}。 */
    public Message peekLast() {
        lock.readLock().lock();
        try {
            if (history.isEmpty()) {
                return null;
            }
            return history.get(history.size() - 1);
        } finally {
            lock.readLock().unlock();
        }
    }

    private void trimMemoryLocked() {
        int overflow = history.size() - MEMORY_SOFT_LIMIT;
        if (overflow > 0) {
            history.subList(0, overflow).clear();
            memoryTrimmed = true;
        }
    }

    /**
     * 选窗 / 快照用的历史源。裁切后使用进程内完整序列，不再每轮重读 JSONL。
     */
    private List<Message> historyForWindowLocked() {
        if (!memoryTrimmed) {
            return history;
        }
        return transcript;
    }
}
