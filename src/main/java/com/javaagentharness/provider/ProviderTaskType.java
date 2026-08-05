package com.javaagentharness.provider;

/**
 * LLM 调用场景，供 {@link RoutingProvider} 选路。
 */
public enum ProviderTaskType {
    /** 主 Agent ReAct 循环。 */
    MAIN,
    /** 子智能体探索。 */
    SUBAGENT,
    /** 上下文压缩 / 摘要。 */
    COMPACT
}
