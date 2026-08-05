package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolResult;

/**
 * 所有具体工具必须实现的通用接口。
 */
public interface BaseTool {

    /** 工具的全局唯一名称（大模型通过这个名字调用它）。 */
    String name();

    /** 提交给大模型的工具元信息和参数 JSON Schema。 */
    ToolDefinition definition();

    /**
     * 是否为纯只读工具。
     * <p>
     * 引擎对「不改工作区」的工具可并行执行；见 {@link #mutatesWorkspace()}。
     * 默认按「有副作用」处理，新增工具时务必显式覆写。
     */
    default boolean isReadOnly() {
        return false;
    }

    /**
     * 是否会修改工作区文件系统。
     * <p>
     * 与 {@link #isReadOnly()} 分离：例如 {@code post_board} 会写黑板但非只读，
     * 却不改工作区，仍可与其它探索工具并行。
     * 默认：非只读即视为会改工作区。
     */
    default boolean mutatesWorkspace() {
        return !isReadOnly();
    }

    /**
     * 执行具体业务逻辑。
     * <p>
     * 参数为原始 JSON，反序列化由各个具体工具内部自行处理。
     *
     * @return 工具执行的控制台输出或文本结果
     * @throws Exception 底层物理错误，由 Registry 封装后返回给模型
     */
    String execute(RequestContext context, JsonNode args) throws Exception;

    /**
     * Registry 入口：默认可把 {@link #execute} 包装为 {@link ToolResult#ok}。
     * 需要携带 {@code exitCode} 等结构化字段的工具（如 bash）应覆写本方法。
     */
    default ToolResult run(RequestContext context, ToolCall call) throws Exception {
        return ToolResult.ok(call.id(), execute(context, call.arguments()));
    }
}
