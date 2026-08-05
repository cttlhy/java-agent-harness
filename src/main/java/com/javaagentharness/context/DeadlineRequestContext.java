package com.javaagentharness.context;

import com.javaagentharness.provider.ProviderTaskType;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * 为请求上下文绑定绝对截止时间。
 */
public final class DeadlineRequestContext implements RequestContext {

    private final RequestContext parent;
    private final Instant deadline;

    public DeadlineRequestContext(RequestContext parent, Instant deadline) {
        this.parent = Objects.requireNonNull(parent, "parent");
        this.deadline = Objects.requireNonNull(deadline, "deadline");
    }

    public RequestContext parent() {
        return parent;
    }

    public Instant deadlineInstant() {
        return deadline;
    }

    @Override
    public boolean isCancelled() {
        return parent.isCancelled();
    }

    @Override
    public Optional<Instant> deadline() {
        return Optional.of(deadline);
    }

    @Override
    public int spawnDepth() {
        return parent.spawnDepth();
    }

    @Override
    public ProviderTaskType providerTaskType() {
        return parent.providerTaskType();
    }

    @Override
    public RequestContext withSpawnDepth(int depth) {
        return new DeadlineRequestContext(parent.withSpawnDepth(depth), deadline);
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
        return new DeadlineRequestContext(parent.withSessionId(sessionId), deadline);
    }

    @Override
    public RequestContext withDeadline(Instant newDeadline) {
        return new DeadlineRequestContext(parent, newDeadline);
    }

    @Override
    public RequestContext withProviderTaskType(com.javaagentharness.provider.ProviderTaskType taskType) {
        return new DeadlineRequestContext(parent.withProviderTaskType(taskType), deadline);
    }
}
