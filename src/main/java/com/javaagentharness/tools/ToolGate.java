package com.javaagentharness.tools;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 按请求上下文裁剪可见工具集（Plan 模式、委派深度、只读权限等）。
 */
public final class ToolGate {

    private static final Set<String> SPAWN_TOOLS = Set.of(
            "spawn_subagent",
            "spawn_parallel_subagents");

    private static final Set<String> PLAN_HIDDEN_SIDE_EFFECTS = Set.of(
            "write_file",
            "bash",
            "edit_file");

    private final Predicate<ToolDefinition> extraFilter;

    public ToolGate() {
        this(null);
    }

    public ToolGate(Predicate<ToolDefinition> extraFilter) {
        this.extraFilter = extraFilter;
    }

    /**
     * 从已注册工具中筛出当前上下文可用的定义列表。
     */
    public List<ToolDefinition> filter(List<ToolDefinition> all, RequestContext ctx, GateOptions options) {
        Objects.requireNonNull(all, "all");
        GateOptions opts = options == null ? GateOptions.defaults() : options;
        RequestContext safeCtx = ctx;
        int depth = safeCtx == null ? 0 : safeCtx.spawnDepth();

        List<ToolDefinition> out = new ArrayList<>(all.size());
        for (ToolDefinition def : all) {
            if (def == null || def.name() == null) {
                continue;
            }
            String name = def.name();
            if (depth > 0 && SPAWN_TOOLS.contains(name)) {
                continue;
            }
            if (opts.readOnly() && isSideEffectTool(name)) {
                continue;
            }
            if (opts.planMode() && PLAN_HIDDEN_SIDE_EFFECTS.contains(name)) {
                continue;
            }
            if (!opts.planMode() && "todo_write".equals(name) && !opts.forceTodoTool()) {
                // 非 plan 模式默认不暴露 todo_write，除非显式强制
                continue;
            }
            if (extraFilter != null && !extraFilter.test(def)) {
                continue;
            }
            out.add(def);
        }
        return out;
    }

    private static boolean isSideEffectTool(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.equals("write_file")
                || n.equals("edit_file")
                || n.equals("bash")
                || n.equals("todo_write")
                || SPAWN_TOOLS.contains(n);
    }

    public record GateOptions(boolean planMode, boolean readOnly, boolean forceTodoTool) {
        public static GateOptions defaults() {
            return new GateOptions(false, false, false);
        }

        public static GateOptions plan(boolean planMode) {
            return new GateOptions(planMode, false, planMode);
        }

        public static GateOptions forReadOnly() {
            return new GateOptions(false, true, false);
        }
    }
}
