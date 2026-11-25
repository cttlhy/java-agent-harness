package com.javaagentharness.observability;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolResult;
import com.javaagentharness.tools.BaseTool;
import com.javaagentharness.tools.MiddlewareFunc;
import com.javaagentharness.tools.Registry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;

/**
 * 包装真实 {@link Registry} 的装饰器：为每次工具调用挂子 Span，并记录墙钟耗时。
 * <p>
 * 不修改具体工具源码；审批等前置守卫仍通过内层 {@link Registry#use} 挂载。
 */
public final class ToolLatencyTracker implements Registry {

    private static final Logger log = LoggerFactory.getLogger(ToolLatencyTracker.class);
    private static final int ARGUMENTS_ATTR_LIMIT = 500;

    private final Registry next;

    public ToolLatencyTracker(Registry next) {
        this.next = Objects.requireNonNull(next, "next");
    }

    @Override
    public void register(BaseTool tool) {
        next.register(tool);
    }

    @Override
    public void use(MiddlewareFunc middleware) {
        next.use(middleware);
    }

    @Override
    public List<ToolDefinition> getAvailableTools() {
        return next.getAvailableTools();
    }

    @Override
    public List<ToolDefinition> toolsFor(RequestContext ctx) {
        return next.toolsFor(ctx);
    }

    @Override
    public boolean isReadOnly(String toolName) {
        return next.isReadOnly(toolName);
    }

    @Override
    public boolean mutatesWorkspace(String toolName) {
        return next.mutatesWorkspace(toolName);
    }

    @Override
    public ToolResult execute(RequestContext context, ToolCall call) {
        Trace.StartResult started = Trace.startSpan(context, "Tool." + call.name());
        RequestContext toolCtx = started.context();
        Span span = started.span();
        span.addAttribute("tool_name", call.name());
        if (call.id() != null) {
            span.addAttribute("tool_call_id", call.id());
        }
        if (call.arguments() != null) {
            span.addAttribute("arguments", truncate(call.arguments().toString(), ARGUMENTS_ATTR_LIMIT));
        }

        long startNanos = System.nanoTime();
        try {
            ToolResult result = next.execute(toolCtx, call);
            if (result.outcome() != null) {
                span.addAttribute("outcome", result.outcome().name());
            }
            if (result.isError()) {
                span.recordError(result.output());
                if (result.errorCode() != null) {
                    span.addAttribute("error_code", result.errorCode().name());
                }
                if (result.isUnknown()) {
                    span.addAttribute("unknown_state", true);
                }
            }
            return result;
        } catch (RuntimeException e) {
            span.recordError(e);
            throw e;
        } finally {
            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;
            span.addAttribute("latency_ms", latencyMs);
            span.endSpan();
            log.info("[ToolTracker] 🛠 工具 {} 物理耗时: {}ms", call.name(), latencyMs);
        }
    }

    private static String truncate(String value, int limit) {
        if (value == null || value.length() <= limit) {
            return value;
        }
        return value.substring(0, limit) + "...(truncated)";
    }
}
