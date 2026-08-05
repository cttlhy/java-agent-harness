package com.javaagentharness.tools;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.context.ToolErrorClassifier;
import com.javaagentharness.context.ToolException;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.schema.ToolResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link Registry} 的默认实现，以工具名作为 Key 进行 O(1) 路由查找。
 * <p>
 * 只负责物理执行并回传原始输出 / Error Code；救援文案注入由引擎层 {@code Loop} 完成。
 * 支持全局 {@link MiddlewareFunc} 链：在底层工具执行前依次判定，任一拒绝则短路返回错误。
 */
public class DefaultRegistry implements Registry {

    private static final Logger log = LoggerFactory.getLogger(DefaultRegistry.class);

    private final Map<String, BaseTool> tools = new LinkedHashMap<>();
    private final List<MiddlewareFunc> middlewares = new ArrayList<>();
    private final ToolGate toolGate;
    private volatile ToolGate.GateOptions gateOptions = ToolGate.GateOptions.defaults();

    public static DefaultRegistry newRegistry() {
        return new DefaultRegistry();
    }

    public DefaultRegistry() {
        this.toolGate = new ToolGate();
    }

    public DefaultRegistry(ToolGate toolGate) {
        this.toolGate = toolGate == null ? new ToolGate() : toolGate;
    }

    /** 配置本 Registry 的默认裁剪选项（如 planMode）。 */
    public void setGateOptions(ToolGate.GateOptions options) {
        this.gateOptions = options == null ? ToolGate.GateOptions.defaults() : options;
    }

    public ToolGate.GateOptions gateOptions() {
        return gateOptions;
    }

    @Override
    public void register(BaseTool tool) {
        String name = tool.name();
        if (tools.containsKey(name)) {
            log.warn("[Warning] 工具 '{}' 已经被注册，将被覆盖。", name);
        }
        tools.put(name, tool);
        log.info("[Registry] 成功挂载工具: {}", name);
    }

    @Override
    public void use(MiddlewareFunc middleware) {
        if (middleware == null) {
            throw new IllegalArgumentException("middleware 不能为空");
        }
        middlewares.add(middleware);
    }

    @Override
    public List<ToolDefinition> getAvailableTools() {
        List<ToolDefinition> defs = new ArrayList<>(tools.size());
        for (BaseTool tool : tools.values()) {
            defs.add(tool.definition());
        }
        return defs;
    }

    @Override
    public List<ToolDefinition> toolsFor(RequestContext ctx) {
        return toolGate.filter(getAvailableTools(), ctx, gateOptions);
    }

    @Override
    public ToolResult execute(RequestContext context, ToolCall call) {
        // 1. 路由查找
        BaseTool tool = tools.get(call.name());
        if (tool == null) {
            String errMsg = String.format("Error: 系统中不存在名为 '%s' 的工具。", call.name());
            return ToolResult.error(call.id(), errMsg, ToolErrorCode.UNKNOWN);
        }

        // 2. Middleware 守卫 + 3. 工具执行：统一兜底，避免中间件异常穿透 Loop
        try {
            for (MiddlewareFunc mw : middlewares) {
                MiddlewareFunc.Decision decision = mw.apply(context, call);
                if (decision == null || !decision.allowed()) {
                    String reason = decision == null || decision.rejectReason() == null
                            ? "未提供拒绝原因"
                            : decision.rejectReason();
                    log.warn("[Registry] 工具 {} 被 Middleware 拦截: {}", call.name(), reason);
                    ToolErrorCode code = decision.errorCode() == null
                            ? ToolErrorCode.UNKNOWN
                            : decision.errorCode();
                    // 必须返回 Error，强制大模型阅读拒绝理由
                    return ToolResult.error(
                            call.id(),
                            String.format("执行被系统拦截。原因: %s", reason),
                            code);
                }
            }

            return tool.run(context, call);
        } catch (ToolException e) {
            String raw = String.format("Error executing %s: %s", call.name(), e.getMessage());
            return ToolResult.error(call.id(), raw, e.getCode());
        } catch (Exception e) {
            log.warn("[Registry] 工具 {} 执行/中间件异常: {}", call.name(), e.toString());
            ToolErrorCode code = ToolErrorClassifier.fromThrowable(e);
            String raw = String.format("Error executing %s: %s", call.name(), e.getMessage());
            return ToolResult.error(call.id(), raw, code);
        }
    }

    @Override
    public boolean isReadOnly(String toolName) {
        BaseTool tool = tools.get(toolName);
        return tool != null && tool.isReadOnly();
    }

    @Override
    public boolean mutatesWorkspace(String toolName) {
        BaseTool tool = tools.get(toolName);
        if (tool == null) {
            return true;
        }
        return tool.mutatesWorkspace();
    }
}
