package com.javaagentharness.tools;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.context.ChildRequestContext;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.SubagentReport;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.Usage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 派出深度探索子智能体的工具。
 * <p>
 * 对应 Go 侧 {@code internal/tools/subagent.go}。
 * P0 护栏：禁止超过 {@link #MAX_SPAWN_DEPTH} 的递归委派；返回结构化
 * {@link SubagentReport} 格式化文本（含 Token 用量与触及文件）。
 */
public class SubagentTool implements BaseTool {

    private static final Logger log = LoggerFactory.getLogger(SubagentTool.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ToolDefinition DEFINITION;

    /**
     * 最大委派深度：根 Agent（depth=0）可 spawn 一次；子智能体（depth≥1）禁止再 spawn。
     */
    public static final int MAX_SPAWN_DEPTH = 1;

    static {
        ObjectNode taskPromptProperty = JsonNodeFactory.instance.objectNode();
        taskPromptProperty.put("type", "string");
        taskPromptProperty.put("description", "给子智能体下达的明确指令。");
        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.set("task_prompt", taskPromptProperty);
        ObjectNode inputSchema = JsonNodeFactory.instance.objectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        inputSchema.set("required", JsonNodeFactory.instance.arrayNode().add("task_prompt"));
        DEFINITION = new ToolDefinition(
                "spawn_subagent",
                "派出一个专门用于深度探索（Exploration）的子智能体。"
                        + "当你需要阅读大量代码、跨文件查找逻辑时请调用此工具。"
                        + "它在探索完毕后，会给你返回一份极度精炼的摘要报告。"
                        + "注意：子智能体不可再次委派（最大深度=" + MAX_SPAWN_DEPTH + "）。",
                inputSchema);
    }

    private final AgentRunner runner;
    /** 为子智能体准备的专属、受限的「只读」注册表。 */
    private final Registry readOnlyRegistry;
    /** 暂时用 Object 规避包循环依赖，底层通过断言使用。 */
    private final Object reporter;

    public SubagentTool(AgentRunner runner, Registry readOnlyRegistry, Object reporter) {
        this.runner = runner;
        this.readOnlyRegistry = readOnlyRegistry;
        this.reporter = reporter;
    }

    @Override
    public String name() {
        return DEFINITION.name();
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public String execute(RequestContext context, JsonNode args) throws Exception {
        SubagentArgs input;
        try {
            input = MAPPER.treeToValue(args, SubagentArgs.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("解析参数失败: " + e.getMessage(), e);
        }
        if (input.taskPrompt() == null || input.taskPrompt().isBlank()) {
            throw new IllegalArgumentException("解析参数失败: 缺少 task_prompt");
        }

        // 【P0 护栏】禁止递归 spawn，防止指数爆炸烧 Token
        int depth = context.spawnDepth();
        if (depth >= MAX_SPAWN_DEPTH) {
            String reason = String.format(
                    "派生子智能体被拒绝：当前委派深度=%d，已达到上限 %d，禁止递归 spawn。",
                    depth, MAX_SPAWN_DEPTH);
            log.warn("[Subagent] {}", reason);
            return SubagentReport.failure(reason, java.util.List.of(), Usage.EMPTY).formatForParent();
        }

        ChildRequestContext childCtx = context.spawnChild();
        log.info("[Subagent] 🚀 主 Agent 发起委派（depth {}→{}）: [{}]...",
                depth, childCtx.spawnDepth(), input.taskPrompt());

        // 【核心降维打击】：拉起一个完全物理隔离的子循环
        // 把针对该任务的专项指令传给子智能体，并仅提供 readOnlyRegistry。
        SubagentReport report;
        try {
            report = runner.runSub(childCtx, input.taskPrompt(), readOnlyRegistry, reporter);
        } catch (Exception e) {
            // Go 侧：把失败信息作为普通工具结果返回（error=nil），避免打断主 Agent 循环
            return SubagentReport.failure(
                    "子智能体执行失败: " + e.getMessage(),
                    java.util.List.of(),
                    Usage.EMPTY).formatForParent();
        }

        log.info("[Subagent] ✅ 子智能体任务结束。{}", report);
        return report.formatForParent();
    }

    private record SubagentArgs(@JsonProperty("task_prompt") String taskPrompt) {
    }
}
