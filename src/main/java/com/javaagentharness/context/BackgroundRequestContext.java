package com.javaagentharness.context;

/**
 * 对应 Go 的 {@code context.Background()}，永不取消。
 */
public final class BackgroundRequestContext implements RequestContext {

    public static final BackgroundRequestContext INSTANCE = new BackgroundRequestContext();

    private BackgroundRequestContext() {
    }

    @Override
    public boolean isCancelled() {
        return false;
    }
}
