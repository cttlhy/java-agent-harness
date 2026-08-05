package com.javaagentharness.engine;

import com.javaagentharness.context.RequestContext;

/**
 * 定义了 Agent 引擎向外界输出信息的规范。
 * <p>
 * 这使得引擎可以无缝切换终端 (CLI)、飞书、钉钉甚至 WebUI 等不同的展现层。
 */
public interface Reporter {

    /** 当模型开始进行慢思考 (Reasoning) 时调用。 */
    void onThinking(RequestContext context);

    /** 当模型决定并发调用工具时调用。 */
    void onToolCall(RequestContext context, String toolName, String args);

    /** 当工具在底层执行完毕并返回结果时调用。 */
    void onToolResult(RequestContext context, String toolName, String result, boolean isError);

    /** 当模型宣告任务完成，向用户输出最终纯文本回答时调用（非流式整段）。 */
    void onMessage(RequestContext context, String content);

    /** 流式输出开始（首个 content 增量到达前）。默认无操作。 */
    default void onMessageStart(RequestContext context) {
    }

    /** 流式文本增量。默认无操作。 */
    default void onMessageDelta(RequestContext context, String delta) {
    }

    /** 流式输出结束。默认无操作。 */
    default void onMessageEnd(RequestContext context) {
    }

    /**
     * 在引擎执行线程上绑定本 Reporter，供 Middleware 等无 Reporter 入参的路径取用。
     * <p>
     * CLI 默认无操作；飞书等渠道可覆盖为 ThreadLocal 绑定。
     */
    default void bind() {
    }

    /** 解除 {@link #bind()} 的绑定；须在任务结束的 finally 中调用。 */
    default void unbind() {
    }
}
