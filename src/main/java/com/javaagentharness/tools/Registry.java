package com.javaagentharness.tools;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolResult;

import java.util.List;

/**
 * 工具的注册与分发接口。
 */
public interface Registry {

    /** 挂载一个新工具到系统中。 */
    void register(BaseTool tool);

    /** 挂载全局 Middleware；在工具物理执行前按挂载顺序依次判定。 */
    void use(MiddlewareFunc middleware);

    /** 返回当前系统挂载的所有工具 Schema，供 Main Loop 交给 Provider。 */
    List<ToolDefinition> getAvailableTools();

    /**
     * 按请求上下文裁剪后的工具 Schema；默认等价于 {@link #getAvailableTools()}。
     */
    default List<ToolDefinition> toolsFor(RequestContext ctx) {
        return getAvailableTools();
    }

    /** 路由并执行模型请求的工具调用。 */
    ToolResult execute(RequestContext context, ToolCall call);

    /**
     * 判断工具是否只读。未知工具名按「有副作用」处理。
     */
    boolean isReadOnly(String toolName);

    /**
     * 判断工具是否会修改工作区。未知工具名按「会修改」处理。
     * <p>
     * 并行调度以本方法为准（而非 {@link #isReadOnly(String)}），
     * 以便区分「写黑板」与「写文件」。
     */
    default boolean mutatesWorkspace(String toolName) {
        return !isReadOnly(toolName);
    }
}
