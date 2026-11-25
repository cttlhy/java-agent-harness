package com.javaagentharness.engine;

import com.javaagentharness.context.PromptComposer;
import com.javaagentharness.context.RecoveryManager;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.memory.CompactionContext;
import com.javaagentharness.memory.Compactor;
import com.javaagentharness.memory.ModelProfile;
import com.javaagentharness.memory.TokenBudget;
import com.javaagentharness.memory.SessionSummaryStore;
import com.javaagentharness.memory.TokenMeter;
import com.javaagentharness.memory.WorkingMemory;
import com.javaagentharness.observability.ContextObservation;
import com.javaagentharness.observability.Span;
import com.javaagentharness.observability.Trace;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.provider.ProviderTaskType;
import com.javaagentharness.provider.TokenSink;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.SubagentReport;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.schema.ToolOutcome;
import com.javaagentharness.schema.ToolResult;
import com.javaagentharness.schema.Usage;
import com.javaagentharness.tools.AgentRunner;
import com.javaagentharness.tools.Registry;
import com.javaagentharness.tools.TodoStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 微型 OS 的核心驱动（对应 Go 版 {@code AgentEngine}）。
 * <p>
 * WorkDir 跟随 {@link Session}，Engine 持有 Provider、按工作区解析的 Registry，以及自愈用的
 * {@link RecoveryManager}。上下文压缩由 {@link TokenMeter} + {@link Compactor} 按模型 Token 水位自适应驱动。
 * 单次 {@link #run} 内通过 {@link ReminderInjector} 监控重复失败并注入死循环打断；
 * Plan 模式下，未完成待办会拦截一次“直接收尾”，待办连续多轮不变会复诵原始目标。
 * 资源熔断见 {@link RunBudget}（默认以费用 / Token 为主；回合可选）。
 * <p>
 * 另提供 {@link #runSub}：专为 Subagent 的一次性受限循环，不依赖外部 Session。
 */
public class Loop implements AgentRunner {

    private static final Logger log = LoggerFactory.getLogger(Loop.class);

    /** 单次 run 最多回合数；超限强制结束。 */
    /**
     * 需要显式回合上限时的常用值（Benchmark / {@link RunBudget#ofMaxTurns}）。
     * 默认 {@link RunBudget#defaults()} 不限制回合。
     */
    public static final int DEFAULT_MAX_TURNS = 30;

    /** 子智能体最多回合数，防止探索过深卡死。 */
    public static final int DEFAULT_MAX_SUB_TURNS = 10;

    private static final String SUBAGENT_SYSTEM_PROMPT = """
            你是一个专门负责深度探索的探路者 (Explorer Subagent)。
            你的任务是根据主架构师的指令，在当前工作区内仔细阅读代码、查阅日志，搜集足够的信息。
            【核心纪律】
            1. 你必须、且只能依靠内置工具（如 bash 的 find/grep，或 read_file）去寻找答案。绝对不允许凭空捏造或猜测！
            2. 如果你没有找到确切的答案，你必须继续使用工具深入搜索。
            3. 当且仅当你找到了确切的线索后，停止调用工具，直接输出一段纯文本作为你的终极汇报。主架构师会根据你的汇报来做下一步决策。
            【协作】
            若可用 post_board / read_board：先 read_board 查看同伴是否已有线索，找到关键发现后用 post_board 写入精炼摘要，避免重复探索。
            """;

    /** 窗口最多消息条数（再交给 Compactor 做水位线降级）。 */
    public static final int WORKING_MEMORY_MAX_MESSAGES = WorkingMemory.DEFAULT_MAX_MESSAGES;

    private static final int TOOL_RESULT_DISPLAY_LIMIT = 200;

    private final LLMProvider provider;
    private final WorkDirRegistry registryLookup;
    private final boolean planMode;
    private final Compactor compactor;
    private final ModelProfile modelProfile;
    private final TokenMeter tokenMeter;
    private final TokenBudget tokenBudget;
    /** 工具失败时的自愈管理器（对应 Go 版 {@code AgentEngine.recovery}）。 */
    private final RecoveryManager recovery;
    private final RunBudget runBudget;
    private final int maxTurns;
    private final int maxTotalTokens;
    private final double maxCostUsd;

    /** 最近一次 {@link #run} 实际执行的 Turn 数（含中途异常中断时的已完成回合）。 */
    private int lastTurnCount;

    /** 本 run 内由 Usage 累加的 Token（不依赖 CostTracker）。 */
    private int runConsumedTokens;

    /** 本 run 实际执行过的工具次数（含子代理）。并行工具用原子计数。 */
    private final AtomicInteger observedToolCalls = new AtomicInteger();

    /** 其中被权限策略拒绝的次数，对应 {@link ToolErrorCode#PERMISSION_DENIED}。 */
    private final AtomicInteger observedPermissionDenials = new AtomicInteger();

    /**
     * 本 run 内上次发给 API 的稳定上下文前缀（含 system）；常规回合只在其尾部追加 delta。
     * {@link #resetStableContext()} 在每次 {@link #run} 开始时清零。
     */
    private List<Message> stablePrefix = List.of();

    /** {@link #stablePrefix} 已纳入的 Session 历史条数（不含 system）。 */
    private int stableSessionCount;

    public Loop(LoopConfig config) {
        Objects.requireNonNull(config, "config");
        this.provider = config.provider();
        this.registryLookup = config.registryLookup();
        this.planMode = config.planMode();
        this.compactor = config.compactor();
        this.modelProfile = config.modelProfile();
        this.tokenMeter = new TokenMeter(this.modelProfile);
        this.tokenBudget = this.modelProfile.budget();
        this.recovery = config.recovery();
        this.runBudget = config.runBudget();
        this.maxTurns = runBudget.maxTurns();
        this.maxTotalTokens = runBudget.maxTotalTokens();
        this.maxCostUsd = runBudget.maxCostUsd();
        log.info("[Engine] Adaptive compression: model={}, contextWindow={}, soft/hard/target={}/{}/{}, "
                        + "planMode={}, maxTurns={}, maxTotalTokens={}, maxCostUsd={}",
                this.modelProfile.modelId(),
                this.modelProfile.contextWindow(),
                tokenBudget.softLimit(),
                tokenBudget.hardLimit(),
                tokenBudget.targetLimit(),
                this.planMode,
                this.maxTurns > 0 ? this.maxTurns : "unlimited",
                this.maxTotalTokens > 0 ? this.maxTotalTokens : "unlimited",
                this.maxCostUsd > 0 ? this.maxCostUsd : "unlimited");
    }

    public Loop(LLMProvider provider, WorkDirRegistry registryLookup) {
        this(LoopConfig.of(provider, registryLookup));
    }

    public Loop(LLMProvider provider, WorkDirRegistry registryLookup, Compactor compactor) {
        this(LoopConfig.of(provider, registryLookup).withCompactor(compactor));
    }

    public Loop(
            LLMProvider provider,
            WorkDirRegistry registryLookup,
            Compactor compactor,
            ModelProfile modelProfile) {
        this(LoopConfig.of(provider, registryLookup)
                .withCompactor(compactor)
                .withModelProfile(modelProfile));
    }

    public Loop(
            LLMProvider provider,
            WorkDirRegistry registryLookup,
            boolean planMode,
            Compactor compactor,
            ModelProfile modelProfile) {
        this(LoopConfig.of(provider, registryLookup)
                .withPlanMode(planMode)
                .withCompactor(compactor)
                .withModelProfile(modelProfile));
    }

    public Loop(
            LLMProvider provider,
            WorkDirRegistry registryLookup,
            boolean planMode,
            Compactor compactor,
            ModelProfile modelProfile,
            RecoveryManager recovery) {
        this(LoopConfig.of(provider, registryLookup)
                .withPlanMode(planMode)
                .withCompactor(compactor)
                .withModelProfile(modelProfile)
                .withRecovery(recovery));
    }

    public Loop(
            LLMProvider provider,
            WorkDirRegistry registryLookup,
            boolean planMode,
            Compactor compactor,
            ModelProfile modelProfile,
            RecoveryManager recovery,
            int maxTurns) {
        this(LoopConfig.of(provider, registryLookup)
                .withPlanMode(planMode)
                .withCompactor(compactor)
                .withModelProfile(modelProfile)
                .withRecovery(recovery)
                .withRunBudget(RunBudget.ofMaxTurns(maxTurns)));
    }

    public Loop(
            LLMProvider provider,
            WorkDirRegistry registryLookup,
            boolean planMode,
            Compactor compactor,
            ModelProfile modelProfile,
            RecoveryManager recovery,
            RunBudget runBudget) {
        this(new LoopConfig(
                provider,
                registryLookup,
                planMode,
                compactor,
                modelProfile,
                recovery,
                runBudget == null ? RunBudget.defaults() : runBudget));
    }

    public TokenBudget tokenBudget() {
        return tokenBudget;
    }

    public TokenMeter tokenMeter() {
        return tokenMeter;
    }

    public ModelProfile modelProfile() {
        return modelProfile;
    }

    public boolean planMode() {
        return planMode;
    }

    public int maxTurns() {
        return maxTurns;
    }

    public RunBudget runBudget() {
        return runBudget;
    }

    /** 最近一次 {@link #run} 实际执行的 Turn 数。 */
    public int lastTurnCount() {
        return lastTurnCount;
    }

    /**
     * 驱动一次 ReAct 循环；调用方须先将用户消息 {@link Session#append} 进 Session。
     *
     * @return 本轮 run 的回合数与结束原因
     */
    public RunResult run(RequestContext context, Session session, Reporter reporter) {
        Objects.requireNonNull(session, "session");
        Reporter activeReporter = reporter != null ? reporter : new ConsoleReporter();
        String workDir = session.getWorkDir();
        Registry registry = registryLookup.registryFor(workDir);

        log.info("[Engine] 唤醒会话 [{}]，锁定工作区: {} (PlanMode: {})",
                session.getId(), workDir, planMode);

        // 【埋点 1】：开启 Root Span，记录整个任务生命周期
        // 若外层（如 CLI.TaskRun）已有父 Span，则本层只挂子树，由最外层统一导出，避免重复/覆盖落盘。
        boolean outermostTrace = Trace.spanOf(context) == null;
        Trace.StartResult root = Trace.startSpan(context, "Agent.Run");
        RequestContext ctx = root.context().withSessionId(session.getId());
        Span rootSpan = root.span();
        rootSpan.addAttribute("SessionID", session.getId());
        rootSpan.addAttribute("WorkDir", workDir);

        int turnCount = 0;
        lastTurnCount = 0;
        runConsumedTokens = 0;
        observedToolCalls.set(0);
        observedPermissionDenials.set(0);
        resetStableContext();
        RunResult.Outcome outcome = RunResult.Outcome.COMPLETED;
        try {
            Message systemMsg = new PromptComposer(workDir, planMode).build();
            // 单次 run 内跟踪连续失败；跨 run 重置，避免共享 Engine 串会话污染
            ReminderInjector reminder = new ReminderInjector();
            boolean completionGateUsed = false;

            while (true) {
                if (isStopped(ctx)) {
                    activeReporter.onMessage(ctx, stoppedMessage(ctx));
                    log.info("[Engine] 检测到取消或 deadline，退出循环。");
                    outcome = RunResult.Outcome.CANCELLED;
                    break;
                }

                if (maxTurns > 0 && turnCount >= maxTurns) {
                    String haltMsg = String.format(
                            "⛔ 已达到最大回合数上限（%d），引擎强制结束任务，避免继续消耗 API。",
                            maxTurns);
                    log.warn("[Engine] {}", haltMsg);
                    activeReporter.onMessage(ctx, haltMsg);
                    session.append(new Message(Role.USER, "[SYSTEM HALT]\n" + haltMsg));
                    runTextOnlyWrapUp(ctx, systemMsg, session, activeReporter, "max_turns");
                    outcome = RunResult.Outcome.HALTED;
                    break;
                }

                String budgetHalt = budgetHaltMessage(session);
                if (budgetHalt != null) {
                    log.warn("[Engine] {}", budgetHalt);
                    activeReporter.onMessage(ctx, budgetHalt);
                    session.append(new Message(Role.USER, "[SYSTEM HALT]\n" + budgetHalt));
                    runTextOnlyWrapUp(ctx, systemMsg, session, activeReporter, "budget");
                    outcome = RunResult.Outcome.BUDGET;
                    break;
                }

                turnCount++;
                lastTurnCount = turnCount;

                // 【埋点 2】：记录单次 Turn 循环
                Trace.StartResult turn = Trace.startSpan(ctx, "Turn-" + turnCount);
                RequestContext turnCtx = turn.context();
                Span turnSpan = turn.span();
                try {
                    log.info("========== [Turn {}{}] 开始 ==========",
                            turnCount,
                            maxTurns > 0 ? "/" + maxTurns : "");

                    List<ToolDefinition> availableTools = registry.toolsFor(turnCtx);
                    List<Message> contextHistory = withTodoSnapshot(
                            workDir, session.getId(),
                            buildContextHistory(turnCtx, systemMsg, session, availableTools, false));
                    turnSpan.addAttribute("context_message_count", contextHistory.size());

                    log.info("[Engine] Action...");
                    Message actionMsg;
                    AtomicBoolean streamed = new AtomicBoolean(false);
                    AtomicBoolean streamClosed = new AtomicBoolean(false);
                    // 【埋点 4】：记录 Action 调用（流式推送 content 增量，改善首字节体感）
                    Trace.StartResult act = Trace.startSpan(turnCtx, "LLM.Action");
                    try {
                        // Action 阶段重新选窗（含 tools schema 预留）
                        contextHistory = withTodoSnapshot(
                                workDir, session.getId(),
                                buildContextHistory(act.context(), systemMsg, session, availableTools, false));
                        TokenSink sink = new TokenSink() {
                            @Override
                            public void accept(String delta) {
                                if (delta == null || delta.isEmpty()) {
                                    return;
                                }
                                if (streamed.compareAndSet(false, true)) {
                                    activeReporter.onMessageStart(turnCtx);
                                }
                                activeReporter.onMessageDelta(turnCtx, delta);
                            }

                            @Override
                            public void onComplete() {
                                if (streamed.get() && streamClosed.compareAndSet(false, true)) {
                                    activeReporter.onMessageEnd(turnCtx);
                                }
                            }
                        };
                        actionMsg = generateWithRetry(
                                act.context(), systemMsg, session, availableTools, contextHistory, sink);
                    } catch (RuntimeException e) {
                        act.span().recordError(e);
                        throw new IllegalStateException("Action 阶段失败", e);
                    } finally {
                        act.span().endSpan();
                    }

                    if (isStopped(turnCtx)) {
                        activeReporter.onMessage(turnCtx, stoppedMessage(turnCtx));
                        log.info("[Engine] 行动阶段后检测到取消或 deadline，退出循环。");
                        outcome = RunResult.Outcome.CANCELLED;
                        break;
                    }

                    session.append(actionMsg);

                    // 未产生增量时回退整段 onMessage；已流式结束则跳过
                    if (!streamed.get()) {
                        String actionContent = actionMsg.getContent();
                        if (actionContent != null && !actionContent.isEmpty()) {
                            activeReporter.onMessage(turnCtx, actionContent);
                        }
                    } else if (streamClosed.compareAndSet(false, true)) {
                        // Provider 未回调 onComplete 时兜底收尾
                        activeReporter.onMessageEnd(turnCtx);
                    }

                    List<ToolCall> toolCalls = actionMsg.getToolCalls();
                    if (toolCalls == null || toolCalls.isEmpty()) {
                        if (holdForOpenTodos(session, completionGateUsed)) {
                            completionGateUsed = true;
                            continue;
                        }
                        log.info("[Engine] 任务完成，退出循环。");
                        outcome = RunResult.Outcome.COMPLETED;
                        break;
                    }

                    log.info("[Engine] 模型请求调用 {} 个工具（只读并行，副作用串行）...", toolCalls.size());
                    // 传 turnCtx：并发工具共享同一 Turn 节点上下文
                    ToolPhaseOutcome phase = executeToolCallsParallel(
                            turnCtx, registry, session, toolCalls, activeReporter, reminder);
                    if (phase == ToolPhaseOutcome.HALT) {
                        log.warn("[Engine] Reminder HALT 生效，强制无工具收尾后退出。");
                        runTextOnlyWrapUp(turnCtx, systemMsg, session, activeReporter, "HALT");
                        outcome = RunResult.Outcome.HALTED;
                        break;
                    }
                    reciteIfTodosStalled(reminder, session);
                } finally {
                    turnSpan.endSpan();
                }
            }
        } finally {
            ContextObservation.rollup(
                    rootSpan, observedToolCalls.get(), observedPermissionDenials.get());
            rootSpan.addAttribute("turn_count", turnCount);
            rootSpan.addAttribute("outcome", outcome.name());
            rootSpan.endSpan();
            if (outermostTrace) {
                try {
                    var exported = Trace.exportTrace(rootSpan, workDir, session.getId());
                    log.info("📊 [Tracing] JSON: {}", exported.jsonFile());
                    log.info("📊 [Tracing] 打开甘特图回放: {}", exported.htmlFile().toAbsolutePath());
                } catch (IOException e) {
                    log.warn("[Tracing] 导出 Trace 失败: {}", e.getMessage());
                }
            }
        }
        return new RunResult(turnCount, outcome);
    }

    /** 工具阶段护栏结果：继续 / 硬停。 */
    private enum ToolPhaseOutcome {
        CONTINUE,
        HALT
    }

    /**
     * 强制一轮无工具 Action，让模型输出纯文本总结；不计 turnCount。
     * 若模型仍返回 tool_calls，丢弃工具只保留 content。
     */
    private void runTextOnlyWrapUp(
            RequestContext context,
            Message systemMsg,
            Session session,
            Reporter activeReporter,
            String reason) {
        if (isStopped(context)) {
            return;
        }
        log.info("[Engine] 强制无工具收尾回合 (reason={})...", reason);
        try {
            List<Message> history = buildContextHistory(
                    context, systemMsg, session, Collections.emptyList(), false);
            Trace.StartResult wrap = Trace.startSpan(context, "LLM.WrapUp");
            Message reply;
            try {
                reply = generateWithRetry(
                        wrap.context(), systemMsg, session,
                        Collections.emptyList(), history);
            } finally {
                wrap.span().endSpan();
            }
            // 丢弃 tool_calls，只保留文本
            Message textOnly = new Message(Role.ASSISTANT, reply.getContent(), null, null, reply.getUsage());
            session.append(textOnly);
            String content = textOnly.getContent();
            if (content != null && !content.isEmpty()) {
                activeReporter.onMessage(context, content);
            }
        } catch (RuntimeException e) {
            log.warn("[Engine] 无工具收尾失败 (reason={}): {}", reason, e.getMessage());
            activeReporter.onMessage(context,
                    "⚠️ 引擎尝试让模型收尾时失败：" + e.getMessage());
        }
    }

    private Message generateWithRetry(
            RequestContext context,
            Message systemMsg,
            Session session,
            List<ToolDefinition> tools,
            List<Message> initialHistory) {
        return generateWithRetry(context, systemMsg, session, tools, initialHistory, null);
    }

    private Message generateWithRetry(
            RequestContext context,
            Message systemMsg,
            Session session,
            List<ToolDefinition> tools,
            List<Message> initialHistory,
            TokenSink sink) {
        List<Message> history = initialHistory;
        int estimated = tokenMeter.estimatePromptTokens(history, tools);
        try {
            return invokeAndObserve(context, history, tools, estimated, sink);
        } catch (RuntimeException e) {
            if (!isContextLengthError(e)) {
                throw e;
            }
            log.warn("[Engine] 检测到上下文超窗，执行兜底压缩后重试一次: {}", rootMessage(e));
            history = buildContextHistory(context, systemMsg, session, tools, true);
            estimated = tokenMeter.estimatePromptTokens(history, tools);
            return invokeAndObserve(context, history, tools, estimated, sink);
        }
    }

    private Message invokeAndObserve(
            RequestContext context,
            List<Message> history,
            List<ToolDefinition> tools,
            int estimated,
            TokenSink sink) {
        return invokeAndObserveFull(context, history, tools, estimated, sink).message();
    }

    private GenerationResult invokeAndObserveFull(
            RequestContext context,
            List<Message> history,
            List<ToolDefinition> tools,
            int estimated) {
        return invokeAndObserveFull(context, history, tools, estimated, null);
    }

    private GenerationResult invokeAndObserveFull(
            RequestContext context,
            List<Message> history,
            List<ToolDefinition> tools,
            int estimated,
            TokenSink sink) {
        TokenMeter.PromptBreakdown window = tokenMeter.breakdown(history, tools);
        ContextObservation.recordWindow(
                Trace.spanOf(context),
                window.totalTokens(),
                window.messageTokens(),
                window.toolTokens());
        GenerationResult result = provider.generateStreaming(context, history, tools, sink);
        tokenMeter.observe(estimated, result.usage());
        recordUsageOnSpan(context, result.usage());
        accumulateRunTokens(result.usage());
        if (result.usage().isPresent()) {
            log.info("[Engine] Usage promptTokens={} (est={}), utilization={}% , scale={}",
                    result.usage().promptTokens(),
                    estimated,
                    String.format(Locale.ROOT, "%.1f", tokenMeter.lastUtilization() * 100),
                    String.format(Locale.ROOT, "%.3f", tokenMeter.scaleFactor()));
        }
        return result;
    }

    private void accumulateRunTokens(Usage usage) {
        if (usage == null || !usage.isPresent()) {
            return;
        }
        int total = usage.totalTokens();
        if (total <= 0) {
            total = usage.promptTokens() + usage.completionTokens();
        }
        if (total > 0) {
            runConsumedTokens += total;
        }
    }

    /**
     * @return 若触发 Token/费用熔断则返回面向用户的说明；否则 null
     */
    private String budgetHaltMessage(Session session) {
        int sessionTokens = session.getTotalPromptTokens() + session.getTotalCompletionTokens();
        int tokens = Math.max(runConsumedTokens, sessionTokens);
        if (maxTotalTokens > 0 && tokens >= maxTotalTokens) {
            return String.format(
                    "⛔ 已达到本任务 Token 预算上限（已用 %d / 上限 %d），引擎强制结束，避免继续消耗 API。",
                    tokens, maxTotalTokens);
        }
        if (maxCostUsd > 0 && session.getTotalCostUsd() >= maxCostUsd) {
            return String.format(
                    Locale.ROOT,
                    "⛔ 已达到本任务费用预算上限（已用 $%.4f / 上限 $%.4f），引擎强制结束，避免继续消耗 API。",
                    session.getTotalCostUsd(), maxCostUsd);
        }
        return null;
    }

    /** 即使未包装 CostTracker，也将 Token 用量写回当前 LLM Span。 */
    private static void recordUsageOnSpan(RequestContext context, Usage usage) {
        if (usage == null || !usage.isPresent()) {
            return;
        }
        Span span = Trace.spanOf(context);
        if (span == null) {
            return;
        }
        span.addAttribute("prompt_tokens", usage.promptTokens());
        span.addAttribute("completion_tokens", usage.completionTokens());
        span.addAttribute("total_tokens", usage.totalTokens());
    }

    /**
     * Plan 模式下，模型不再调用工具、但还有未完成待办时，拦截一次并要求继续或说明原因。
     * 每个 run 只拦截一次，避免和“用户接受提前结束”死循环。
     */
    private boolean holdForOpenTodos(Session session, boolean alreadyHeld) {
        if (!planMode || alreadyHeld) {
            return false;
        }
        List<TodoStore.TodoItem> open = TodoStore.openItems(session.getWorkDir(), session.getId());
        if (open.isEmpty()) {
            return false;
        }
        String goal = WorkingMemory.goalExcerpt(session.snapshotHistory(), 400);
        session.append(new Message(Role.USER, TodoStore.completionGateMessage(open, goal)));
        log.info("[Engine] 完成闸门：仍有 {} 项未完成待办，拦截一次。", open.size());
        return true;
    }

    /** Plan 模式下，待办连续多轮没变时把原始目标和待办再推回上下文。 */
    private void reciteIfTodosStalled(ReminderInjector reminder, Session session) {
        if (!planMode) {
            return;
        }
        String workDir = session.getWorkDir();
        String sessionId = session.getId();
        ReminderInjector.Decision decision = reminder.noteTodoProgress(
                TodoStore.progressDigest(workDir, sessionId),
                WorkingMemory.goalExcerpt(session.snapshotHistory(), 400),
                TodoStore.formatSnapshot(workDir, sessionId));
        if (decision.isNudge() && decision.message() != null) {
            session.append(decision.message());
            log.warn("[Engine] 待办停滞，已复诵原始目标与当前待办。");
        }
    }

    private List<Message> withTodoSnapshot(String workDir, String sessionId, List<Message> history) {
        if (!planMode || history == null) {
            return history;
        }
        Message snapshot = TodoStore.snapshotMessage(workDir, sessionId);
        if (snapshot == null) {
            return history;
        }
        List<Message> withTodo = new ArrayList<>(history.size() + 1);
        withTodo.addAll(history);
        withTodo.add(snapshot);
        return withTodo;
    }

    private void resetStableContext() {
        stablePrefix = List.of();
        stableSessionCount = 0;
    }

    /**
     * 装配发给 LLM 的上下文：append-only 稳定前缀 + 尾部增量；仅在触及 hard 水位或超窗兜底时大跳压缩。
     */
    private List<Message> buildContextHistory(
            RequestContext traceCtx,
            Message systemMsg,
            Session session,
            List<ToolDefinition> tools,
            boolean aggressive) {
        List<Message> sessionHistory = session.snapshotHistory();
        stableSessionCount = Math.min(stableSessionCount, sessionHistory.size());

        if (aggressive) {
            List<Message> context = buildFreshContext(
                    systemMsg, sessionHistory, tools, true, session.getWorkDir(), session.getId());
            int beforeTokens = tokenMeter.estimatePromptTokens(context, tools);
            int beforeMessages = context.size();
            context = compactor.compactAggressive(
                    context,
                    tokenBudget,
                    tokenMeter,
                    tools,
                    new CompactionContext(provider, session.getWorkDir(), session.getId()));
            ContextObservation.recordCompaction(
                    traceCtx,
                    "aggressive",
                    beforeTokens,
                    tokenMeter.estimatePromptTokens(context, tools),
                    beforeMessages,
                    context.size());
            commitStableContext(context, sessionHistory.size());
            return context;
        }

        List<Message> context;
        if (stablePrefix.isEmpty()) {
            context = buildFreshContext(
                    systemMsg, sessionHistory, tools, false, session.getWorkDir(), session.getId());
        } else {
            context = appendSessionDelta(stablePrefix, sessionHistory, stableSessionCount);
        }

        int estimated = tokenMeter.estimatePromptTokens(context, tools);
        if (estimated >= tokenBudget.hardLimit()) {
            log.warn("[Engine] 估算 promptTokens={} 触及 hard={}，触发大跳压缩...",
                    estimated, tokenBudget.hardLimit());
            int beforeMessages = context.size();
            context = compactor.compactHardJump(
                    context,
                    tokenBudget,
                    tokenMeter,
                    tools,
                    new CompactionContext(provider, session.getWorkDir(), session.getId()));
            ContextObservation.recordCompaction(
                    traceCtx,
                    "hard_jump",
                    estimated,
                    tokenMeter.estimatePromptTokens(context, tools),
                    beforeMessages,
                    context.size());
        }

        commitStableContext(context, sessionHistory.size());
        return context;
    }

    private List<Message> buildFreshContext(
            Message systemMsg,
            List<Message> sessionHistory,
            List<ToolDefinition> tools,
            boolean towardTarget,
            String workDir,
            String sessionId) {
        int systemCost = tokenMeter.estimateMessage(systemMsg);
        int toolsCost = tokenMeter.estimateTools(tools);
        int limit = towardTarget ? tokenBudget.targetLimit() : tokenBudget.hardLimit();
        int workingBudget = Math.max(64, limit - systemCost - toolsCost);
        List<Message> working = WorkingMemory.select(
                sessionHistory, workingBudget, WORKING_MEMORY_MAX_MESSAGES, tokenMeter);
        Message summaryMsg = null;
        if (droppedEarlyHistory(sessionHistory, working)) {
            String summary = SessionSummaryStore.latest(workDir, sessionId);
            if (summary != null && !summary.isBlank()) {
                summaryMsg = Compactor.summaryNote(summary);
                int tighter = Math.max(64, workingBudget - tokenMeter.estimateMessage(summaryMsg));
                if (tighter < workingBudget) {
                    working = WorkingMemory.select(
                            sessionHistory, tighter, WORKING_MEMORY_MAX_MESSAGES, tokenMeter);
                }
            }
        }
        List<Message> context = new ArrayList<>(2 + working.size());
        context.add(systemMsg);
        if (summaryMsg != null) {
            context.add(summaryMsg);
        }
        context.addAll(working);
        return context;
    }

    /** 窗口没有装下历史的第一条，说明早期原文已被裁掉。 */
    private static boolean droppedEarlyHistory(List<Message> history, List<Message> window) {
        if (history == null || history.isEmpty() || window == null) {
            return false;
        }
        Message first = history.get(0);
        for (Message msg : window) {
            if (msg == first) {
                return false;
            }
        }
        return true;
    }

    private static List<Message> appendSessionDelta(
            List<Message> prefix,
            List<Message> sessionHistory,
            int incorporatedSessionCount) {
        if (incorporatedSessionCount >= sessionHistory.size()) {
            return prefix;
        }
        List<Message> delta = sessionHistory.subList(incorporatedSessionCount, sessionHistory.size());
        if (delta.isEmpty()) {
            return prefix;
        }
        List<Message> context = new ArrayList<>(prefix.size() + delta.size());
        context.addAll(prefix);
        context.addAll(delta);
        return context;
    }

    private void commitStableContext(List<Message> context, int sessionSize) {
        stablePrefix = List.copyOf(context);
        stableSessionCount = sessionSize;
    }

    static boolean isContextLengthError(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("context length")
                        || lower.contains("context_length")
                        || lower.contains("maximum context")
                        || lower.contains("too many tokens")
                        || lower.contains("prompt is too long")
                        || lower.contains("token limit")
                        || lower.contains("max_tokens")
                        || lower.contains("exceeds the limit")
                        || lower.contains("context window")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String rootMessage(Throwable error) {
        Throwable cur = error;
        while (cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur.getMessage();
    }

    /**
     * 连续的只读 ToolCall 可并行执行；有副作用的 ToolCall 严格按模型给出的顺序串行执行。
     * 每个副作用调用也会成为前后只读批次之间的屏障，避免 read-after-write / write-after-read
     * 观察到不一致状态。全部完成后仍按原始顺序将 Observation 写入 Session。
     * 随后串行调用 {@link ReminderInjector}，避免并发写失败计数器。
     *
     * @return 护栏决策；{@link ToolPhaseOutcome#CONTINUE} 表示可进入下一回合
     */
    private ToolPhaseOutcome executeToolCallsParallel(
            RequestContext context,
            Registry registry,
            Session session,
            List<ToolCall> toolCalls,
            Reporter activeReporter,
            ReminderInjector reminder) {
        ToolInvocation[] invocations = new ToolInvocation[toolCalls.size()];
        int next = 0;
        while (next < toolCalls.size()) {
            ToolCall call = toolCalls.get(next);
            if (registry.mutatesWorkspace(call.name())) {
                log.info("  -> [Seq-{}] 串行执行副作用工具: {}, 参数: {}",
                        next, call.name(), call.arguments());
                invocations[next] = invokeOrCancel(
                        context, registry, call, activeReporter, "Seq-" + next);
                next++;
                continue;
            }

            int batchStart = next;
            while (next < toolCalls.size() && !registry.mutatesWorkspace(toolCalls.get(next).name())) {
                next++;
            }
            @SuppressWarnings("unchecked")
            CompletableFuture<Void>[] futures = new CompletableFuture[next - batchStart];
            for (int i = batchStart; i < next; i++) {
                final int idx = i;
                final ToolCall readCall = toolCalls.get(i);
                futures[i - batchStart] = CompletableFuture.runAsync(() -> {
                    log.info("  -> [Go-{}] 并行执行只读工具: {}, 参数: {}",
                            idx, readCall.name(), readCall.arguments());
                    invocations[idx] = invokeOrCancel(
                            context, registry, readCall, activeReporter, "Go-" + idx);
                });
            }
            CompletableFuture.allOf(futures).join();
        }
        log.info("[Engine] 本轮工具执行完毕，开始聚合观察结果 (Observation)...");

        Message[] observationMsgs = new Message[invocations.length];
        for (int i = 0; i < invocations.length; i++) {
            observationMsgs[i] = invocations[i].observation();
        }
        session.append(Arrays.asList(observationMsgs));

        // 死循环打断：按工具原始顺序串行检查；Nudge 只注入一次，Halt 立即结束
        for (ToolInvocation invocation : invocations) {
            if (invocation.result() == null) {
                continue;
            }
            ReminderInjector.Decision decision = reminder.check(invocation.call(), invocation.result());
            if (decision.isNudge()) {
                session.append(decision.message());
                log.warn("[Engine] 已向会话注入死循环打断 Reminder（工具: {}）",
                        invocation.call().name());
            } else if (decision.isHalt()) {
                session.append(decision.message());
                activeReporter.onMessage(context, decision.message().getContent());
                log.warn("[Engine] 死循环硬停（工具: {}）", invocation.call().name());
                return ToolPhaseOutcome.HALT;
            }
        }
        return ToolPhaseOutcome.CONTINUE;
    }

    private ToolInvocation invokeOrCancel(
            RequestContext context,
            Registry registry,
            ToolCall call,
            Reporter activeReporter,
            String tag) {
        if (isStopped(context)) {
            return new ToolInvocation(
                    call,
                    null,
                    new Message(
                            Role.USER,
                            stoppedMessage(context),
                            null,
                            call.id(),
                            null,
                            ToolOutcome.UNKNOWN,
                            null));
        }
        return invokeTool(context, registry, call, activeReporter, tag);
    }

    private ToolInvocation invokeTool(
            RequestContext context,
            Registry registry,
            ToolCall call,
            Reporter activeReporter,
            String tag) {
        activeReporter.onToolCall(context, call.name(),
                call.arguments() == null ? "" : call.arguments().toString());

        // 底层物理执行工具
        ToolResult result = registry.execute(context, call);
        noteToolOutcome(result);

        // 【核心拦截与注入】失败时交由 RecoveryManager 按 Error Code 注入救援指南
        String finalOutput = result.output() == null ? "" : result.output();
        if (result.isError()) {
            finalOutput = recovery.analyzeAndInject(result);
            log.info("  -> [{}] 注入救援指南: {}", tag, finalOutput);
        } else {
            log.info("  -> [{}] 工具执行成功 (返回 {} 字节)", tag, finalOutput.length());
        }

        String displayOutput = finalOutput;
        if (displayOutput.length() > TOOL_RESULT_DISPLAY_LIMIT) {
            displayOutput = displayOutput.substring(0, TOOL_RESULT_DISPLAY_LIMIT) + "... (已截断)";
        }
        activeReporter.onToolResult(context, call.name(), displayOutput, result.isError());

        // 将注入过 Recovery Hint 的最终结果写入上下文历史
        return new ToolInvocation(call, result, toolObservation(finalOutput, call.id(), result));
    }

    private void noteToolOutcome(ToolResult result) {
        if (result == null) {
            return;
        }
        observedToolCalls.incrementAndGet();
        if (result.errorCode() == ToolErrorCode.PERMISSION_DENIED) {
            observedPermissionDenials.incrementAndGet();
        }
    }

    /** 单次工具调用的原始结果 + Observation，供 Reminder 串行分析。 */
    private record ToolInvocation(ToolCall call, ToolResult result, Message observation) {
    }

    /**
     * 专为 Subagent 拉起的一次性受限循环。
     * <p>
     * 不依赖外部 Session，打完就跑。Reporter 透传自主线程，并打上 {@code [Subagent]} 标记，
     * 便于终端看到子智能体工作轨迹。子智能体仅能使用传入的只读工具注册表，且强制关闭慢思考。
     * 多轮 Token 用量归集进 {@link SubagentReport#usage()}；触及文件路径写入
     * {@link SubagentReport#filesTouched()}。
     *
     * @param context          请求上下文（取消 / 超时 / spawn 深度）
     * @param taskPrompt       主架构师下达的探索指令
     * @param readOnlyRegistry 子智能体专用的只读工具注册表
     * @param reporter         主线程 Reporter（可为 null）；类型为 {@link Reporter}
     * @return 子智能体结构化报告
     */
    @Override
    public SubagentReport runSub(
            RequestContext context,
            String taskPrompt,
            Registry readOnlyRegistry,
            Object reporter) throws Exception {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(readOnlyRegistry, "readOnlyRegistry");
        if (taskPrompt == null || taskPrompt.isBlank()) {
            throw new IllegalArgumentException("子智能体任务指令不能为空");
        }

        Reporter activeReporter = reporter instanceof Reporter r ? r : null;

        // 【核心优化】：子智能体极易偷懒，必须在 System Prompt 中严厉要求必须使用工具
        List<Message> contextHistory = new ArrayList<>();
        contextHistory.add(new Message(Role.SYSTEM, SUBAGENT_SYSTEM_PROMPT));
        contextHistory.add(new Message(Role.USER, taskPrompt));

        Usage totalUsage = Usage.EMPTY;
        Set<String> filesTouched = new LinkedHashSet<>();
        RequestContext subCtx = context.withProviderTaskType(ProviderTaskType.SUBAGENT);
        int turnCount = 0;
        while (true) {
            if (isStopped(subCtx)) {
                return SubagentReport.failure(
                        stoppedMessage(subCtx),
                        List.copyOf(filesTouched),
                        totalUsage);
            }

            turnCount++;
            if (turnCount > DEFAULT_MAX_SUB_TURNS) {
                return SubagentReport.failure(
                        String.format(
                                "子智能体探索过于深入，超过 %d 轮被强制召回，请主 Agent 给它更明确的指令",
                                DEFAULT_MAX_SUB_TURNS),
                        List.copyOf(filesTouched),
                        totalUsage);
            }
            log.info("[Subagent] ========== [Turn {}/{}] depth={} 开始 ==========",
                    turnCount, DEFAULT_MAX_SUB_TURNS, context.spawnDepth());

            // 【驾驭底线】：子智能体仅能获取传入的只读工具注册表
            List<ToolDefinition> availableTools = readOnlyRegistry.getAvailableTools();
            int beforeTokens = tokenMeter.estimatePromptTokens(contextHistory, availableTools);
            int beforeMessages = contextHistory.size();
            List<Message> compactedContext = compactor.compact(
                    contextHistory, tokenBudget, tokenMeter, availableTools);
            if (compactedContext != contextHistory) {
                ContextObservation.recordCompaction(
                        subCtx,
                        "soft",
                        beforeTokens,
                        tokenMeter.estimatePromptTokens(compactedContext, availableTools),
                        beforeMessages,
                        compactedContext.size());
            }

            // 子任务要求急速响应，强制关闭主体的慢思考，直接预测行动
            Message actionMsg;
            try {
                int estimated = tokenMeter.estimatePromptTokens(compactedContext, availableTools);
                GenerationResult gen = invokeAndObserveFull(
                        subCtx, compactedContext, availableTools, estimated);
                totalUsage = totalUsage.plus(gen.usage());
                actionMsg = gen.message();
            } catch (RuntimeException e) {
                throw new IllegalStateException("子智能体推理失败: " + rootMessage(e), e);
            }

            contextHistory.add(actionMsg);

            // 【核心退出条件】：一旦不调用工具，说明已做好总结汇报
            List<ToolCall> toolCalls = actionMsg.getToolCalls();
            if (toolCalls == null || toolCalls.isEmpty()) {
                String content = actionMsg.getContent();
                log.info("[Subagent] 完成。turns={}, usage={}, filesTouched={}",
                        turnCount, totalUsage, filesTouched.size());
                return SubagentReport.success(
                        content == null ? "" : content,
                        List.copyOf(filesTouched),
                        totalUsage);
            }

            collectTouchedFiles(toolCalls, filesTouched);
            log.info("[Subagent] 模型请求调用 {} 个工具（并行）...", toolCalls.size());
            Message[] observationMsgs = executeSubToolCallsParallel(
                    subCtx, readOnlyRegistry, toolCalls, activeReporter);
            contextHistory.addAll(Arrays.asList(observationMsgs));
        }
    }

    /** 从工具参数中提取触及的文件路径（read/write/edit）。 */
    static void collectTouchedFiles(List<ToolCall> toolCalls, Set<String> out) {
        if (toolCalls == null || out == null) {
            return;
        }
        for (ToolCall call : toolCalls) {
            if (call == null || call.name() == null || call.arguments() == null) {
                continue;
            }
            String name = call.name();
            if (!"read_file".equals(name) && !"write_file".equals(name) && !"edit_file".equals(name)) {
                continue;
            }
            var pathNode = call.arguments().get("path");
            if (pathNode != null && pathNode.isTextual()) {
                String path = pathNode.asText();
                if (path != null && !path.isBlank()) {
                    out.add(path.trim());
                }
            }
        }
    }

    /**
     * 子智能体只读工具的并发执行；结果按原始顺序返回 Observation。
     */
    private Message[] executeSubToolCallsParallel(
            RequestContext context,
            Registry readOnlyRegistry,
            List<ToolCall> toolCalls,
            Reporter activeReporter) {
        Message[] observationMsgs = new Message[toolCalls.size()];
        @SuppressWarnings("unchecked")
        CompletableFuture<Void>[] futures = new CompletableFuture[toolCalls.size()];

        for (int i = 0; i < toolCalls.size(); i++) {
            final int idx = i;
            final ToolCall call = toolCalls.get(i);
            futures[i] = CompletableFuture.runAsync(() -> {
                if (isStopped(context)) {
                    observationMsgs[idx] = new Message(
                            Role.USER,
                            stoppedMessage(context),
                            null,
                            call.id(),
                            null,
                            ToolOutcome.UNKNOWN,
                            null);
                    return;
                }

                String displayName = "[Subagent] " + call.name();
                // 【可视化的关键】：让终端用户看到 Subagent 正在干嘛
                if (activeReporter != null) {
                    activeReporter.onToolCall(
                            context,
                            displayName,
                            call.arguments() == null ? "" : call.arguments().toString());
                }

                ToolResult result = readOnlyRegistry.execute(context, call);
                noteToolOutcome(result);
                String finalOutput = result.output() == null ? "" : result.output();
                if (result.isError()) {
                    finalOutput = recovery.analyzeAndInject(result);
                }

                if (activeReporter != null) {
                    String display = finalOutput;
                    if (display.length() > TOOL_RESULT_DISPLAY_LIMIT) {
                        display = display.substring(0, TOOL_RESULT_DISPLAY_LIMIT) + "... (已截断)";
                    }
                    activeReporter.onToolResult(context, displayName, display, result.isError());
                }

                observationMsgs[idx] = toolObservation(finalOutput, call.id(), result);
            });
        }

        CompletableFuture.allOf(futures).join();
        return observationMsgs;
    }

    private static Message toolObservation(String content, String toolCallId, ToolResult result) {
        return new Message(Role.USER, content, null, toolCallId, null,
                result.outcome(), result.errorCode());
    }

    private static boolean isStopped(RequestContext context) {
        return context.isCancelled() || context.isPastDeadline();
    }

    private static String stoppedMessage(RequestContext context) {
        if (context.isPastDeadline()) {
            return "⛔ 任务已超过 deadline，未继续执行。";
        }
        return "⛔ 任务已被取消，未继续执行。";
    }
}
