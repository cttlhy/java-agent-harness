package com.javaagentharness.context;

import com.javaagentharness.provider.ProviderTaskType;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * 为请求上下文绑定固定 sessionId。
 */
public final class SessionBoundRequestContext implements RequestContext {

    private final RequestContext parent;
    private final String sessionId;

    public SessionBoundRequestContext(RequestContext parent, String sessionId) {
        this.parent = Objects.requireNonNull(parent, "parent");
        this.sessionId = sessionId == null || sessionId.isBlank() ? "default" : sessionId;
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
    public ProviderTaskType providerTaskType() {
        return parent.providerTaskType();
    }

    @Override
    public int spawnDepth() {
        return parent.spawnDepth();
    }

    @Override
    public RequestContext withSpawnDepth(int depth) {
        return new SessionBoundRequestContext(parent.withSpawnDepth(depth), sessionId);
    }

    @Override
    public ChildRequestContext spawnChild() {
        return new ChildRequestContext(this, spawnDepth() + 1);
    }

    @Override
    public String sessionId() {
        return sessionId;
    }

    @Override
    public RequestContext withSessionId(String sessionId) {
        return new SessionBoundRequestContext(parent, sessionId);
    }

    @Override
    public RequestContext withDeadline(Instant deadline) {
        return new SessionBoundRequestContext(parent.withDeadline(deadline), sessionId);
    }

    @Override
    public RequestContext withProviderTaskType(ProviderTaskType taskType) {
        return new SessionBoundRequestContext(parent.withProviderTaskType(taskType), sessionId);
    }
}
