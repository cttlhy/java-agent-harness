package com.javaagentharness.context;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 可协作取消的 {@link RequestContext}。
 * <p>
 * 取消是协作式的：调用 {@link #cancel()} 后，引擎与工具在检查点自行中止，
 * 不会强制打断正在执行的本地系统调用（除非工具自身轮询并响应取消）。
 */
public final class CancellableRequestContext implements RequestContext {

    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    @Override
    public boolean isCancelled() {
        return cancelled.get();
    }

    /** 请求取消；可重复调用，幂等。 */
    public void cancel() {
        cancelled.set(true);
    }
}
