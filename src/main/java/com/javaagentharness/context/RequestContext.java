package com.javaagentharness.context;

import com.javaagentharness.provider.ProviderTaskType;

import java.time.Instant;
import java.util.Optional;

/**
 * 对应 Go 的 {@code context.Context}，用于请求取消与超时传播。
 * <p>
 * 另携带 {@link #spawnDepth()}：根 Agent 为 0，每派生子智能体 +1，用于禁止递归 spawn。
 */
public interface RequestContext {

    /** 调用方是否已取消本次请求。 */
    boolean isCancelled();

    /**
     * 绝对截止时间；无 deadline 时返回 {@link Optional#empty()}。
     */
    default Optional<Instant> deadline() {
        return Optional.empty();
    }

    /** 当前时刻是否已超过 {@link #deadline()}。 */
    default boolean isPastDeadline() {
        return deadline().map(d -> Instant.now().isAfter(d)).orElse(false);
    }

    /**
     * 派生携带 deadline 的上下文（取消信号透传）。
     */
    default RequestContext withDeadline(Instant deadline) {
        return new DeadlineRequestContext(this, deadline);
    }

    /**
     * LLM 路由任务类型，供 {@link com.javaagentharness.provider.RoutingProvider} 选路。
     */
    default ProviderTaskType providerTaskType() {
        return ProviderTaskType.MAIN;
    }

    /**
     * 派生携带任务类型的上下文。
     */
    default RequestContext withProviderTaskType(ProviderTaskType taskType) {
        return new ProviderTaskTypeRequestContext(this, taskType);
    }

    /**
     * 当前委派深度。根 Agent / 普通请求为 {@code 0}。
     */
    default int spawnDepth() {
        return 0;
    }

    /**
     * 派生一个携带指定深度的上下文（取消信号透传，可本地 cancel）。
     */
    default RequestContext withSpawnDepth(int depth) {
        return new ChildRequestContext(this, depth);
    }

    /**
     * 派生子智能体上下文：depth+1，且支持本地 {@link ChildRequestContext#cancel()}。
     */
    default ChildRequestContext spawnChild() {
        return new ChildRequestContext(this, spawnDepth() + 1);
    }

    /**
     * 绑定会话 ID 的上下文装饰器（artifact / todos 分目录用）。
     */
    default RequestContext withSessionId(String sessionId) {
        String id = sessionId == null || sessionId.isBlank() ? "default" : sessionId;
        return new SessionBoundRequestContext(this, id);
    }

    /**
     * 当前会话 ID；无绑定会话时返回 {@code "default"}（artifact 等按此分目录）。
     */
    default String sessionId() {
        return "default";
    }
}
