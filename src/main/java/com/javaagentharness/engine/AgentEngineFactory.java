package com.javaagentharness.engine;

import com.javaagentharness.collab.Blackboard;
import com.javaagentharness.collab.BlackboardStore;
import com.javaagentharness.memory.Compactor;
import com.javaagentharness.memory.ModelProfile;
import com.javaagentharness.observability.CostTracker;
import com.javaagentharness.observability.ToolLatencyTracker;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.provider.RetryingProvider;
import com.javaagentharness.provider.RoutingProvider;
import com.javaagentharness.tools.AgentRunner;
import com.javaagentharness.tools.BashTool;
import com.javaagentharness.tools.DefaultRegistry;
import com.javaagentharness.tools.EditFileTool;
import com.javaagentharness.tools.MiddlewareFunc;
import com.javaagentharness.tools.ParallelSubagentTool;
import com.javaagentharness.tools.PostBoardTool;
import com.javaagentharness.tools.ReadBoardTool;
import com.javaagentharness.tools.ReadFileTool;
import com.javaagentharness.tools.Registry;
import com.javaagentharness.tools.SubagentTool;
import com.javaagentharness.tools.TodoWriteTool;
import com.javaagentharness.tools.ToolGate;
import com.javaagentharness.tools.WriteFileTool;
import com.javaagentharness.scheduler.WorkspaceAgentFactory;
import com.javaagentharness.scheduler.WorkspaceTaskScheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 按 Session 工作区缓存 Registry，并在每次任务组装带 {@link CostTracker} 的 {@link Loop}。
 * <p>
 * Provider 装配顺序（由内到外）：base → {@link RoutingProvider}（可选 fallback）→
 * {@link RetryingProvider} → {@link CostTracker}。
 */
public final class AgentEngineFactory implements WorkspaceAgentFactory {

    private final LLMProvider provider;
    private final LLMProvider fallbackProvider;
    private final String modelName;
    private final boolean planMode;
    private final Compactor compactor;
    private final ModelProfile modelProfile;
    private final ConcurrentHashMap<String, Registry> registries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicReference<AgentRunner>> runnersByWorkDir =
            new ConcurrentHashMap<>();
    private final List<MiddlewareFunc> globalMiddlewares = new ArrayList<>();

    public AgentEngineFactory(LLMProvider provider) {
        this(provider, null, false, Compactor.withDefaults(),
                ModelProfile.forModel(provider == null ? null : provider.modelId()));
    }

    public AgentEngineFactory(LLMProvider provider, Compactor compactor) {
        this(provider, null, false, compactor,
                ModelProfile.forModel(provider == null ? null : provider.modelId()));
    }

    public AgentEngineFactory(LLMProvider provider, ModelProfile modelProfile) {
        this(provider, null, false, Compactor.withDefaults(), modelProfile);
    }

    public AgentEngineFactory(
            LLMProvider provider,
            Compactor compactor,
            ModelProfile modelProfile) {
        this(provider, null, false, compactor, modelProfile);
    }

    public AgentEngineFactory(
            LLMProvider provider,
            Boolean planMode,
            Compactor compactor,
            ModelProfile modelProfile) {
        this(provider, null, planMode, compactor, modelProfile);
    }

    public AgentEngineFactory(
            LLMProvider provider,
            LLMProvider fallbackProvider,
            Boolean planMode,
            Compactor compactor,
            ModelProfile modelProfile) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.fallbackProvider = fallbackProvider;
        this.modelName = provider.modelId() == null ? "" : provider.modelId();
        this.planMode = planMode != null && planMode;
        this.compactor = Objects.requireNonNull(compactor, "compactor");
        this.modelProfile = Objects.requireNonNull(modelProfile, "modelProfile");
    }

    public boolean planMode() {
        return planMode;
    }

    /**
     * 挂载全局 Middleware：对新创建及已缓存的所有 Registry 生效。
     */
    public synchronized void use(MiddlewareFunc middleware) {
        Objects.requireNonNull(middleware, "middleware");
        globalMiddlewares.add(middleware);
        for (Registry registry : registries.values()) {
            registry.use(middleware);
        }
    }

    @Override
    public Loop create(String workDir, Session session) {
        return create(workDir, session, RunBudget.defaults());
    }

    /**
     * 与 {@link #create(String, Session)} 相同，但允许评测 / 渠道指定 {@link RunBudget}。
     */
    public Loop create(String workDir, Session session, RunBudget runBudget) {
        registryForWorkDir(workDir);
        LLMProvider base = provider;
        if (fallbackProvider != null) {
            base = RoutingProvider.withFallback(provider, fallbackProvider);
        }
        LLMProvider resilient = new RetryingProvider(base);
        LLMProvider tracked = new CostTracker(resilient, modelName, session);
        Loop loop = new Loop(new LoopConfig(
                tracked,
                this::registryForWorkDir,
                planMode,
                compactor,
                modelProfile,
                null,
                runBudget == null ? RunBudget.defaults() : runBudget));
        String key = WorkspaceTaskScheduler.normalizeWorkDir(workDir);
        runnersByWorkDir.computeIfAbsent(key, k -> new AtomicReference<>()).set(loop);
        return loop;
    }

    public Registry registryForWorkDir(String workDir) {
        String key = WorkspaceTaskScheduler.normalizeWorkDir(workDir);
        return registries.computeIfAbsent(key, this::createRegistry);
    }

    /**
     * 官方只读 Registry：供 {@code runSub} / 子 agent 使用（无写文件 / bash / spawn）。
     */
    public Registry buildReadOnlyRegistry(String workDir) {
        DefaultRegistry registry = DefaultRegistry.newRegistry();
        registry.setGateOptions(ToolGate.GateOptions.forReadOnly());
        registry.register(new ReadFileTool(workDir));
        Blackboard board = BlackboardStore.forWorkDir(workDir);
        registry.register(new ReadBoardTool(board));
        registry.register(new PostBoardTool(board));
        return registry;
    }

    private synchronized Registry createRegistry(String workDir) {
        DefaultRegistry registry = DefaultRegistry.newRegistry();
        registry.setGateOptions(ToolGate.GateOptions.plan(planMode));
        registry.register(new ReadFileTool(workDir));
        registry.register(new BashTool(workDir));
        registry.register(new WriteFileTool(workDir));
        registry.register(new EditFileTool(workDir));
        registry.register(new TodoWriteTool(workDir));

        Blackboard board = BlackboardStore.forWorkDir(workDir);
        registry.register(new PostBoardTool(board));
        registry.register(new ReadBoardTool(board));

        Registry readOnly = buildReadOnlyRegistry(workDir);
        String key = WorkspaceTaskScheduler.normalizeWorkDir(workDir);
        AtomicReference<AgentRunner> runnerRef =
                runnersByWorkDir.computeIfAbsent(key, k -> new AtomicReference<>());
        AgentRunner deferred = (ctx, prompt, reg, reporter) -> {
            AgentRunner runner = runnerRef.get();
            if (runner == null) {
                throw new IllegalStateException("AgentRunner 尚未就绪: " + workDir);
            }
            return runner.runSub(ctx, prompt, reg, reporter);
        };
        registry.register(new SubagentTool(deferred, readOnly, null));
        registry.register(new ParallelSubagentTool(deferred, readOnly, null));

        for (MiddlewareFunc mw : globalMiddlewares) {
            registry.use(mw);
        }
        return new ToolLatencyTracker(registry);
    }
}
