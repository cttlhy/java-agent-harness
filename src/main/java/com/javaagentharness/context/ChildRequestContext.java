package com.javaagentharness.context;

import com.javaagentharness.provider.ProviderTaskType;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 子智能体专用上下文：叠加 spawn 深度，并支持本地取消。
 * <p>
 * {@link #isCancelled()} = 本地取消 ∨ 父上下文取消，形成取消向下传播的调用树。
 * 并行 Fan-out 时可为每个子任务单独 {@link #cancel()}，实现兄弟任务连坐。
 */
public final class ChildRequestContext implements RequestContext {

    private final RequestContext parent;
    private final int spawnDepth;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    public ChildRequestContext(RequestContext parent, int spawnDepth) {
        this.parent = Objects.requireNonNull(parent, "parent");
        if (spawnDepth < 0) {
            throw new IllegalArgumentException("spawnDepth 不能为负数");
        }
        this.spawnDepth = spawnDepth;
    }

    /** depth = parent.spawnDepth() + 1 */
    public static ChildRequestContext spawn(RequestContext parent) {
        Objects.requireNonNull(parent, "parent");
        return new ChildRequestContext(parent, parent.spawnDepth() + 1);
    }

    /** 父上下文（供链路追踪沿调用链解包 Span）。 */
    public RequestContext parent() {
        return parent;
    }

    @Override
    public boolean isCancelled() {
        return cancelled.get() || parent.isCancelled();
    }

    @Override
    public Optional<Instant> deadline() {
        return parent.deadline();
    }

    @Override
    public ProviderTaskType providerTaskType() {
        return parent.providerTaskType();
    }

    /** 仅取消本节点及其后续派生；不影响父与兄弟。 */
    public void cancel() {
        cancelled.set(true);
    }

    @Override
    public int spawnDepth() {
        return spawnDepth;
    }

    @Override
    public RequestContext withSpawnDepth(int depth) {
        // 以本节点为父，保证本节点 cancel 后子孙也能感知
        return new ChildRequestContext(this, depth);
    }

    @Override
    public ChildRequestContext spawnChild() {
        return new ChildRequestContext(this, spawnDepth + 1);
    }

    @Override
    public String sessionId() {
        return parent.sessionId();
    }

    @Override
    public RequestContext withDeadline(Instant deadline) {
        return new ChildRequestContext(parent.withDeadline(deadline), spawnDepth);
    }

    @Override
    public RequestContext withProviderTaskType(ProviderTaskType taskType) {
        return new ChildRequestContext(parent.withProviderTaskType(taskType), spawnDepth);
    }
}
