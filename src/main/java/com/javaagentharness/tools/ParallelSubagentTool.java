package com.javaagentharness.tools;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.context.ChildRequestContext;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.schema.FanOutReport;
import com.javaagentharness.schema.SubagentReport;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.Usage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 并行派出多个只读探索子智能体（Fan-out），阻塞等待全部（或父取消）后聚合报告。
 * <p>
 * 约定：传入的 Registry 必须是只读沙箱（无 write/edit）；同 workDir 写操作仍应走主 Agent
 * 或 Scheduler，避免并行踩踏。
 */
public class ParallelSubagentTool implements BaseTool {

    private static final Logger log = LoggerFactory.getLogger(ParallelSubagentTool.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ToolDefinition DEFINITION;

    /** 单次 Fan-out 最多任务数。 */
    public static final int MAX_TASKS = 8;

    static {
        ObjectNode taskItem = JsonNodeFactory.instance.objectNode();
        taskItem.put("type", "string");
        ObjectNode tasksProp = JsonNodeFactory.instance.objectNode();
        tasksProp.put("type", "array");
        tasksProp.set("items", taskItem);
        tasksProp.put("description", "并行探索任务列表，每项一条明确指令（建议彼此独立）");
        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.set("task_prompts", tasksProp);
        ObjectNode inputSchema = JsonNodeFactory.instance.objectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        inputSchema.set("required", JsonNodeFactory.instance.arrayNode().add("task_prompts"));
        DEFINITION = new ToolDefinition(
                "spawn_parallel_subagents",
                "并行派出多个只读探索子智能体。适合互不依赖的多方向搜索（如同时查密码、查配置、查报错）。"
                        + "全部完成后返回聚合报告（含合计 Token 与文件触及重叠提示）。"
                        + "子智能体不可再委派；父任务取消时会连坐取消未完成的子任务。"
                        + "单次最多 " + MAX_TASKS + " 路。",
                inputSchema);
    }

    private final AgentRunner runner;
    private final Registry readOnlyRegistry;
    private final Object reporter;
    private final ExecutorService pool;

    public ParallelSubagentTool(AgentRunner runner, Registry readOnlyRegistry, Object reporter) {
        this(runner, readOnlyRegistry, reporter, defaultPool());
    }

    public ParallelSubagentTool(
            AgentRunner runner,
            Registry readOnlyRegistry,
            Object reporter,
            ExecutorService pool) {
        this.runner = runner;
        this.readOnlyRegistry = readOnlyRegistry;
        this.reporter = reporter;
        this.pool = pool;
    }

    private static ExecutorService defaultPool() {
        AtomicInteger seq = new AtomicInteger();
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "subagent-fanout-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        return Executors.newFixedThreadPool(Math.min(4, MAX_TASKS), tf);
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
        ParallelArgs input;
        try {
            input = MAPPER.treeToValue(args, ParallelArgs.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("解析参数失败: " + e.getMessage(), e);
        }
        List<String> tasks = normalizeTasks(input.taskPrompts());
        if (tasks.isEmpty()) {
            throw new IllegalArgumentException("解析参数失败: task_prompts 不能为空");
        }
        if (tasks.size() > MAX_TASKS) {
            throw new IllegalArgumentException(
                    "单次并行最多 " + MAX_TASKS + " 路，当前 " + tasks.size());
        }

        int depth = context.spawnDepth();
        if (depth >= SubagentTool.MAX_SPAWN_DEPTH) {
            String reason = String.format(
                    "并行委派被拒绝：当前委派深度=%d，已达到上限 %d，禁止递归 spawn。",
                    depth, SubagentTool.MAX_SPAWN_DEPTH);
            log.warn("[FanOut] {}", reason);
            return SubagentReport.failure(reason, List.of(), Usage.EMPTY).formatForParent();
        }

        log.info("[FanOut] 🚀 并行委派 {} 路（depth {}→{}）...", tasks.size(), depth, depth + 1);

        List<ChildRequestContext> children = new ArrayList<>(tasks.size());
        List<CompletableFuture<FanOutReport.NamedReport>> futures = new ArrayList<>(tasks.size());

        for (int i = 0; i < tasks.size(); i++) {
            final int index = i + 1;
            final String task = tasks.get(i);
            ChildRequestContext child = context.spawnChild();
            children.add(child);
            futures.add(CompletableFuture.supplyAsync(
                    () -> runOne(child, index, task), pool));
        }

        try {
            awaitAllOrParentCancel(context, children, futures);
        } finally {
            if (context.isCancelled()) {
                children.forEach(ChildRequestContext::cancel);
            }
        }

        List<FanOutReport.NamedReport> reports = new ArrayList<>(futures.size());
        for (int i = 0; i < futures.size(); i++) {
            CompletableFuture<FanOutReport.NamedReport> f = futures.get(i);
            if (f.isDone() && !f.isCompletedExceptionally()) {
                reports.add(f.join());
            } else if (f.isCompletedExceptionally()) {
                Throwable ex = unwrap(f);
                reports.add(new FanOutReport.NamedReport(
                        i + 1,
                        tasks.get(i),
                        SubagentReport.failure(
                                "子智能体异常: " + (ex == null ? "unknown" : ex.getMessage()),
                                List.of(),
                                Usage.EMPTY)));
            } else {
                children.get(i).cancel();
                reports.add(new FanOutReport.NamedReport(
                        i + 1,
                        tasks.get(i),
                        SubagentReport.failure("父任务取消，子任务未完成", List.of(), Usage.EMPTY)));
            }
        }

        FanOutReport fanOut = FanOutReport.of(reports);
        log.info("[FanOut] ✅ 完成 success={}/{} usage={}",
                fanOut.successCount(), reports.size(), fanOut.totalUsage());
        return fanOut.formatForParent();
    }

    private FanOutReport.NamedReport runOne(ChildRequestContext child, int index, String task) {
        try {
            SubagentReport report = runner.runSub(child, task, readOnlyRegistry, reporter);
            return new FanOutReport.NamedReport(index, task, report);
        } catch (Exception e) {
            return new FanOutReport.NamedReport(
                    index,
                    task,
                    SubagentReport.failure("子智能体执行失败: " + e.getMessage(), List.of(), Usage.EMPTY));
        }
    }

    private static void awaitAllOrParentCancel(
            RequestContext parent,
            List<ChildRequestContext> children,
            List<CompletableFuture<FanOutReport.NamedReport>> futures) {
        CompletableFuture<Void> all = CompletableFuture.allOf(
                futures.toArray(CompletableFuture[]::new));
        while (!all.isDone()) {
            if (parent.isCancelled()) {
                log.warn("[FanOut] 父任务已取消，连坐取消 {} 个子任务", children.size());
                children.forEach(ChildRequestContext::cancel);
                break;
            }
            try {
                all.get(100, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // TimeoutException / 短暂中断：继续轮询
            }
        }
        // 再给一点时间让已取消的 runSub 收尾
        try {
            all.get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 未完成的在调用方按 failure 处理
        }
    }

    private static Throwable unwrap(CompletableFuture<?> f) {
        try {
            f.join();
            return null;
        } catch (CompletionException e) {
            return e.getCause() == null ? e : e.getCause();
        } catch (Exception e) {
            return e;
        }
    }

    private static List<String> normalizeTasks(List<String> raw) {
        if (raw == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String t : raw) {
            if (t != null && !t.isBlank()) {
                out.add(t.trim());
            }
        }
        return out;
    }

    private record ParallelArgs(@JsonProperty("task_prompts") List<String> taskPrompts) {
    }
}
