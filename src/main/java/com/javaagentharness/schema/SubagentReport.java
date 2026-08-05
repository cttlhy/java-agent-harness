package com.javaagentharness.schema;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 子智能体 Delegate-and-Return 的结构化契约。
 * <p>
 * 父 Agent 不再只拿到自由文本；可消费摘要、触及文件、Token 用量等元数据，
 * 为后续并行冲突检测与预算归集铺路。{@code artifacts} 预留给结构化产出（P1）。
 */
public record SubagentReport(
        String summary,
        Map<String, Object> artifacts,
        List<String> filesTouched,
        Usage usage,
        boolean success
) {

    public SubagentReport {
        summary = summary == null ? "" : summary;
        artifacts = artifacts == null ? Map.of() : Map.copyOf(artifacts);
        filesTouched = filesTouched == null ? List.of() : List.copyOf(filesTouched);
        usage = usage == null ? Usage.EMPTY : usage;
    }

    public static SubagentReport success(String summary, List<String> filesTouched, Usage usage) {
        return new SubagentReport(summary, Map.of(), filesTouched, usage, true);
    }

    public static SubagentReport failure(String reason, List<String> filesTouched, Usage usage) {
        return new SubagentReport(reason, Map.of(), filesTouched, usage, false);
    }

    /** 格式化为父 Agent 可读的工具 Observation（保留结构化元数据行）。 */
    public String formatForParent() {
        StringBuilder sb = new StringBuilder();
        sb.append("【子智能体探索报告】\n");
        sb.append("成功: ").append(success).append('\n');
        if (!filesTouched.isEmpty()) {
            sb.append("触及文件: ").append(String.join(", ", filesTouched)).append('\n');
        }
        if (usage.isPresent()) {
            sb.append(String.format(
                    "Token 用量: prompt=%d completion=%d total=%d%n",
                    usage.promptTokens(),
                    usage.completionTokens(),
                    usage.totalTokens()));
        }
        if (!artifacts.isEmpty()) {
            sb.append("结构化产出: ").append(artifacts).append('\n');
        }
        sb.append("摘要:\n").append(summary);
        return sb.toString();
    }

    @Override
    public String toString() {
        return "SubagentReport{success=" + success
                + ", files=" + filesTouched.size()
                + ", usage=" + usage
                + ", summaryChars=" + Objects.requireNonNullElse(summary, "").length()
                + "}";
    }
}
