package com.javaagentharness.eval;

/**
 * 定义一个需要 Agent 完成并验证的独立任务。
 * <p>
 * 对应 Go 版 {@code internal/eval/benchmark.go} 的 {@code TestCase}。
 */
public record TestCase(
        /** 用例唯一标识 */
        String id,
        /** 用例名称 */
        String name,
        /** 【可选】在 Agent 运行前执行的 bash 脚本（用于初始化靶机代码） */
        String setupScript,
        /** 发送给 Agent 的任务指令 */
        String taskPrompt,
        /** 【核心】Agent 结束后执行的 bash 校验脚本；exit 0 视为成功，其他视为失败 */
        String validateScript,
        /** 允许 Agent 尝试的最大轮数（超时算失败） */
        int maxTurns
) {

    public TestCase {
        id = id == null ? "" : id;
        name = name == null ? "" : name;
        setupScript = setupScript == null ? "" : setupScript;
        taskPrompt = taskPrompt == null ? "" : taskPrompt;
        validateScript = validateScript == null ? "" : validateScript;
        if (maxTurns < 0) {
            maxTurns = 0;
        }
    }
}
