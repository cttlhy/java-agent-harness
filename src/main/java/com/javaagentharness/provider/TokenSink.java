package com.javaagentharness.provider;

/**
 * 流式文本增量回调。仅接收 assistant 的 content 片段（不含 tool_calls JSON）。
 */
@FunctionalInterface
public interface TokenSink {

    /** @param delta 非空文本增量 */
    void accept(String delta);

    /** 流结束（成功收齐）时回调；默认无操作。 */
    default void onComplete() {
    }
}
