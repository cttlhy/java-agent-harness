package com.javaagentharness.engine;

import com.javaagentharness.memory.SessionStore;
import com.javaagentharness.schema.Message;
import com.javaagentharness.scheduler.WorkspaceTaskScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 全局 Session Manager：多用户 / 多终端隔离。
 * <ul>
 *   <li>按 sessionId 隔离对话历史；启动时从 JSONL 恢复</li>
 *   <li>同一 sessionId 不得绑定到不同 workDir（显式校验）</li>
 *   <li>空闲超时 + 容量上限淘汰内存中的 Session（磁盘档案保留）</li>
 * </ul>
 */
public final class SessionManager {

    private static final Logger log = LoggerFactory.getLogger(SessionManager.class);

    public static final int DEFAULT_MAX_SESSIONS = 256;
    public static final Duration DEFAULT_IDLE_TTL = Duration.ofHours(2);

    public static final SessionManager GLOBAL = new SessionManager();

    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final int maxSessions;
    private final Duration idleTtl;
    private final boolean persist;

    public SessionManager() {
        this(DEFAULT_MAX_SESSIONS, DEFAULT_IDLE_TTL, true);
    }

    public SessionManager(int maxSessions, Duration idleTtl, boolean persist) {
        if (maxSessions <= 0) {
            throw new IllegalArgumentException("maxSessions 必须为正数");
        }
        this.maxSessions = maxSessions;
        this.idleTtl = Objects.requireNonNull(idleTtl, "idleTtl");
        this.persist = persist;
    }

    /**
     * 获取或创建会话。
     *
     * @throws IllegalStateException 若已有同 id Session 绑定了不同 workDir
     */
    public Session getOrCreate(String id, String workDir) {
        Objects.requireNonNull(id, "id");
        if (id.isBlank()) {
            throw new IllegalArgumentException("sessionId 不能为空");
        }
        String normalized = WorkspaceTaskScheduler.normalizeWorkDir(workDir);

        Session existing = sessions.get(id);
        if (existing != null) {
            assertSameWorkDir(existing, normalized);
            existing.touch();
            evictIfNeeded(id);
            return existing;
        }

        Session created = sessions.computeIfAbsent(id, key -> createSession(key, normalized));
        assertSameWorkDir(created, normalized);
        created.touch();
        evictIfNeeded(id);
        return created;
    }

    /** 当前内存中的 Session 数量。 */
    public int size() {
        return sessions.size();
    }

    /** 内存中是否持有该 Session。 */
    public boolean contains(String id) {
        return sessions.containsKey(id);
    }

    /** 从内存移除（不删除磁盘 JSONL）；测试用。 */
    public void evict(String id) {
        sessions.remove(id);
    }

    /** 清空内存中的全部 Session（不删磁盘）。 */
    public void clear() {
        sessions.clear();
    }

    private Session createSession(String id, String normalizedWorkDir) {
        List<Message> loaded = persist
                ? SessionStore.load(normalizedWorkDir, id)
                : List.of();
        if (!loaded.isEmpty()) {
            log.info("[SessionManager] 从磁盘恢复会话 id={}, workDir={}, messages={}",
                    id, normalizedWorkDir, loaded.size());
        }
        return new Session(id, normalizedWorkDir, loaded, persist);
    }

    private static void assertSameWorkDir(Session session, String normalizedWorkDir) {
        if (!session.getWorkDir().equals(normalizedWorkDir)) {
            throw new IllegalStateException(String.format(
                    "Session '%s' 已绑定工作区 '%s'，不能再绑定到 '%s'",
                    session.getId(), session.getWorkDir(), normalizedWorkDir));
        }
    }

    /**
     * 先按 idle TTL 淘汰，仍超容量则按最久未更新淘汰。
     * {@code protectId} 为当前正在访问的会话，永不淘汰。
     */
    private void evictIfNeeded(String protectId) {
        Instant now = Instant.now();
        if (!idleTtl.isZero() && !idleTtl.isNegative()) {
            Instant deadline = now.minus(idleTtl);
            sessions.entrySet().removeIf(e ->
                    !e.getKey().equals(protectId)
                            && e.getValue().getUpdatedAt().isBefore(deadline));
        }
        int overflow = sessions.size() - maxSessions;
        if (overflow <= 0) {
            return;
        }
        List<Session> victims = new ArrayList<>(sessions.values());
        victims.sort(Comparator
                .comparing(Session::getUpdatedAt)
                .thenComparing(Session::getId));
        int removed = 0;
        for (Session victim : victims) {
            if (removed >= overflow) {
                break;
            }
            if (victim.getId().equals(protectId)) {
                continue;
            }
            if (sessions.remove(victim.getId(), victim)) {
                removed++;
                log.info("[SessionManager] 容量淘汰会话 id={}, workDir={}",
                        victim.getId(), victim.getWorkDir());
            }
        }
    }
}
