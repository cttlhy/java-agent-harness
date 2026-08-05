package com.javaagentharness.context;

import com.javaagentharness.provider.ProviderTaskType;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * 为请求上下文绑定 LLM 路由任务类型。
 */
public final class ProviderTaskTypeRequestContext implements RequestContext {

    private final RequestContext parent;
    private final ProviderTaskType taskType;

    public ProviderTaskTypeRequestContext(RequestContext parent, ProviderTaskType taskType) {
        this.parent = Objects.requireNonNull(parent, "parent");
        this.taskType = Objects.requireNonNull(taskType, "taskType");
    }

    public RequestContext parent() {
        return parent;
    }

    @Override
    public boolean isCancelled() {
        return parent.isCancelled();
    }

    @Override
    public Optional<Instant> deadline() {
        return parent.deadline();
    }

    @Override
    public int spawnDepth() {
        return parent.spawnDepth();
    }

    @Override
    public ProviderTaskType providerTaskType() {
        return taskType;
    }

    @Override
    public RequestContext withSpawnDepth(int depth) {
        return new ProviderTaskTypeRequestContext(parent.withSpawnDepth(depth), taskType);
    }

    @Override
    public ChildRequestContext spawnChild() {
        return new ChildRequestContext(this, spawnDepth() + 1);
    }

    @Override
    public String sessionId() {
        return parent.sessionId();
    }

    @Override
    public RequestContext withSessionId(String sessionId) {
        return new ProviderTaskTypeRequestContext(parent.withSessionId(sessionId), taskType);
    }

    @Override
    public RequestContext withDeadline(Instant deadline) {
        return new ProviderTaskTypeRequestContext(parent.withDeadline(deadline), taskType);
    }

    @Override
    public RequestContext withProviderTaskType(ProviderTaskType newTaskType) {
        return new ProviderTaskTypeRequestContext(parent, newTaskType);
    }
}
