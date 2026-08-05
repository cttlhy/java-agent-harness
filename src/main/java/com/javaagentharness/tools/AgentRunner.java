package com.javaagentharness.tools;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.SubagentReport;

/**
 * 打破循环依赖的抽象接口。
 * <p>
 * {@link SubagentTool} 位于 tools 包，而完整的 AgentEngine 位于 engine 包。
 * 为了让 Tool 能拉起 Engine，定义此接口供外部注入。
 */
public interface AgentRunner {

    /**
     * 启动一个匿名的、一次性的子智能体任务，并返回结构化报告。
     *
     * @param context          请求上下文（取消 / 超时 / spawn 深度）
     * @param taskPrompt       子智能体任务指令
     * @param readOnlyRegistry 子智能体专用的只读工具注册表
     * @param reporter         暂时用 Object 规避包循环依赖，底层通过断言使用
     * @return 子智能体结构化报告（含摘要、触及文件、Token 用量）
     */
    SubagentReport runSub(
            RequestContext context,
            String taskPrompt,
            Registry readOnlyRegistry,
            Object reporter) throws Exception;
}
