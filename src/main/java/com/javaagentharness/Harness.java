package com.javaagentharness;

import com.javaagentharness.engine.AgentEngineFactory;
import com.javaagentharness.feishu.ApprovalMiddleware;
import com.javaagentharness.memory.Compactor;
import com.javaagentharness.memory.ModelProfile;
import com.javaagentharness.provider.ClaudeProvider;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.provider.OpenAIProvider;
import com.javaagentharness.safety.Approver;
import com.javaagentharness.safety.AutoApprover;
import com.javaagentharness.safety.DenyAllApprover;
import com.javaagentharness.safety.FeishuApprover;
import com.javaagentharness.safety.PermissionEngine;
import com.javaagentharness.safety.PermissionMode;
import com.javaagentharness.safety.SafetyPolicy;
import com.javaagentharness.safety.TerminalApprover;
import com.javaagentharness.tools.MiddlewareFunc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * Harness 统一装配入口：一个 harness，多个薄渠道适配器。
 * <p>
 * 渠道只提供输入、{@link com.javaagentharness.engine.Reporter}、{@link Approver}；
 * Provider / Registry / Middleware / Loop 装配全部归本类。
 */
public final class Harness {

    private static final Logger log = LoggerFactory.getLogger(Harness.class);

    /** 与 {@link com.javaagentharness.observability.CostTracker} 价目表对齐的默认主模型。 */
    public static final String DEFAULT_MODEL = "glm-5.2";

    /** 默认 Claude 兼容 fallback 模型（需 {@code ZHIPU_API_KEY}）。 */
    public static final String DEFAULT_FALLBACK_MODEL = "claude-sonnet-4";

    private Harness() {
    }

    /**
     * Harness 启动选项。
     *
     * @param model            主模型；空则 {@link #DEFAULT_MODEL}
     * @param fallbackModel    fallback 模型；null 表示按环境变量决定，"" 表示禁用
     * @param planMode         是否启用 Plan Mode（todo 工具 + 工具门控）
     * @param permissionMode   权限模式
     * @param approver         渠道审批器；null 时按 permissionMode 推导
     * @param attachApproval   是否挂载审批 Middleware（eval 可关）
     */
    public record BootOptions(
            String model,
            String fallbackModel,
            boolean planMode,
            PermissionMode permissionMode,
            Approver approver,
            boolean attachApproval
    ) {
        public static BootOptions defaults() {
            return new BootOptions(DEFAULT_MODEL, null, false, PermissionMode.AUTO, null, true);
        }

        public BootOptions withModel(String model) {
            return new BootOptions(model, fallbackModel, planMode, permissionMode, approver, attachApproval);
        }

        public BootOptions withFallbackModel(String fallbackModel) {
            return new BootOptions(model, fallbackModel, planMode, permissionMode, approver, attachApproval);
        }

        public BootOptions withPlanMode(boolean planMode) {
            return new BootOptions(model, fallbackModel, planMode, permissionMode, approver, attachApproval);
        }

        public BootOptions withPermissionMode(PermissionMode permissionMode) {
            return new BootOptions(model, fallbackModel, planMode, permissionMode, approver, attachApproval);
        }

        public BootOptions withApprover(Approver approver) {
            return new BootOptions(model, fallbackModel, planMode, permissionMode, approver, attachApproval);
        }

        public BootOptions withAttachApproval(boolean attachApproval) {
            return new BootOptions(model, fallbackModel, planMode, permissionMode, approver, attachApproval);
        }
    }

    /**
     * 已装配的 harness 运行时句柄。
     */
    public record BootResult(
            AgentEngineFactory factory,
            LLMProvider primaryProvider,
            LLMProvider fallbackProvider,
            SafetyPolicy safetyPolicy,
            PermissionEngine permissionEngine,
            String modelName
    ) {
    }

    /**
     * 统一启动：创建主/备 Provider、PermissionEngine、AgentEngineFactory，并按需挂审批 Middleware。
     */
    public static BootResult boot(BootOptions options) {
        BootOptions opts = options == null ? BootOptions.defaults() : options;
        String model = blankTo(opts.model(), DEFAULT_MODEL);
        PermissionMode mode = opts.permissionMode() == null ? PermissionMode.AUTO : opts.permissionMode();

        LLMProvider primary = OpenAIProvider.newZhipuOpenAIProvider(model);
        LLMProvider fallback = resolveFallback(opts.fallbackModel());

        SafetyPolicy safetyPolicy = SafetyPolicy.loadDefault();
        PermissionEngine permissionEngine = new PermissionEngine(safetyPolicy, mode);

        AgentEngineFactory factory = new AgentEngineFactory(
                primary,
                fallback,
                opts.planMode(),
                Compactor.withDefaults(),
                ModelProfile.forModel(model));

        if (opts.attachApproval()) {
            Approver approver = opts.approver() != null ? opts.approver() : defaultApprover(mode);
            MiddlewareFunc mw = ApprovalMiddleware.create(permissionEngine, approver);
            factory.use(mw);
            log.info("[Harness] 已挂载审批 Middleware | policy={} | mode={} | approver={}",
                    safetyPolicy.summary(), mode, approver.getClass().getSimpleName());
        } else {
            log.info("[Harness] 未挂载审批 Middleware（eval/只读装配）| mode={}", mode);
        }

        if (fallback != null) {
            log.info("[Harness] Provider: primary={} fallback={}", model, fallback.modelId());
        } else {
            log.info("[Harness] Provider: primary={} (no fallback)", model);
        }

        return new BootResult(factory, primary, fallback, safetyPolicy, permissionEngine, model);
    }

    /**
     * CLI 默认 Approver。
     */
    public static Approver defaultApprover(PermissionMode mode) {
        Objects.requireNonNull(mode, "mode");
        return switch (mode) {
            case AUTO -> AutoApprover.INSTANCE;
            case ASK -> TerminalApprover.INSTANCE;
            case DENY -> DenyAllApprover.INSTANCE;
        };
    }

    /**
     * 飞书渠道固定 ASK + FeishuApprover。
     */
    public static BootOptions feishuOptions(boolean planMode) {
        return BootOptions.defaults()
                .withPlanMode(planMode)
                .withPermissionMode(PermissionMode.ASK)
                .withApprover(FeishuApprover.of(com.javaagentharness.feishu.ApprovalManager.GLOBAL));
    }

    /**
     * Eval 渠道：AUTO + 仍挂 deny 硬阻断，可用 AutoApprover。
     */
    public static BootOptions evalOptions(String model) {
        return BootOptions.defaults()
                .withModel(model)
                .withPermissionMode(PermissionMode.AUTO)
                .withApprover(AutoApprover.INSTANCE)
                .withAttachApproval(true);
    }

    /**
     * 解析 fallback：
     * <ul>
     *   <li>{@code fallbackModel == ""} → 禁用</li>
     *   <li>{@code fallbackModel} 非空 → 用 ClaudeProvider</li>
     *   <li>{@code null} → 看 {@code JAVA_AGENT_HARNESS_FALLBACK_PROVIDER=claude} 或 {@code JAVA_AGENT_HARNESS_FALLBACK_MODEL}</li>
     * </ul>
     */
    static LLMProvider resolveFallback(String fallbackModel) {
        if (fallbackModel != null && fallbackModel.isBlank()) {
            return null;
        }
        String model = fallbackModel;
        if (model == null) {
            String envProvider = System.getenv("JAVA_AGENT_HARNESS_FALLBACK_PROVIDER");
            String envModel = System.getenv("JAVA_AGENT_HARNESS_FALLBACK_MODEL");
            if (envModel != null && !envModel.isBlank()) {
                model = envModel.trim();
            } else if (envProvider != null && envProvider.equalsIgnoreCase("claude")) {
                model = DEFAULT_FALLBACK_MODEL;
            } else {
                return null;
            }
        }
        try {
            return ClaudeProvider.newZhipuClaudeProvider(model);
        } catch (RuntimeException e) {
            log.warn("[Harness] Claude fallback 初始化失败，继续无 fallback: {}", e.getMessage());
            return null;
        }
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
