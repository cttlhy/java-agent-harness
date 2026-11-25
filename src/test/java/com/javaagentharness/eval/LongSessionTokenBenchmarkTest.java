package com.javaagentharness.eval;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.collab.Blackboard;
import com.javaagentharness.context.PromptComposer;
import com.javaagentharness.engine.Loop;
import com.javaagentharness.memory.Compactor;
import com.javaagentharness.memory.ModelProfile;
import com.javaagentharness.memory.TokenBudget;
import com.javaagentharness.memory.TokenMeter;
import com.javaagentharness.memory.WorkingMemory;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.tools.BashTool;
import com.javaagentharness.tools.DefaultRegistry;
import com.javaagentharness.tools.EditFileTool;
import com.javaagentharness.tools.ParallelSubagentTool;
import com.javaagentharness.tools.PostBoardTool;
import com.javaagentharness.tools.ReadBoardTool;
import com.javaagentharness.tools.ReadFileTool;
import com.javaagentharness.tools.Registry;
import com.javaagentharness.tools.SubagentTool;
import com.javaagentharness.tools.TodoWriteTool;
import com.javaagentharness.tools.WriteFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 离线对比长会话 Prompt Token。口径对齐生产 Loop：
 * <ul>
 *   <li>计数：{@code TokenMeter.estimatePromptTokens(messages, tools)} = System + 对话 + 工具 schema</li>
 *   <li>选窗预算：{@code hardLimit - systemCost - toolsCost}，与 {@code Loop.buildFreshContext} 一致</li>
 *   <li>hardLimit 来自 {@code ModelProfile.budget()}：已扣除输出预留与 5% 安全余量</li>
 *   <li>输出预留 / 安全余量只决定何时压缩，不计入对比的 Token 分子分母</li>
 * </ul>
 * 不调 LLM。数字是估算 Prompt Token，不含 completion。
 */
class LongSessionTokenBenchmarkTest {

    private static final int TURNS = 80;
    private static final int TOOL_PAYLOAD_CHARS = 8_000;

    @TempDir
    Path tempDir;

    @Test
    void glm128kLongSessionPromptTokensDrop() {
        Result r = run(ModelProfile.zhipuGlm("glm-5.2"));
        print("glm-128k", r);
        assertThat(r.harnessCumulative()).isLessThan(r.naiveCumulative());
    }

    @Test
    void local8kLongSessionPromptTokensDrop() {
        Result r = run(ModelProfile.local8k("local-8k"));
        print("local-8k", r);
        assertThat(r.harnessCumulative()).isLessThan(r.naiveCumulative());
        assertThat(r.lastHarness()).isLessThan(r.lastNaive());
    }

    private Result run(ModelProfile profile) {
        TokenMeter meter = new TokenMeter(profile);
        TokenBudget budget = profile.budget();
        Compactor compactor = Compactor.withDefaults();

        String workDir = tempDir.toAbsolutePath().toString();
        Message systemMsg = new PromptComposer(workDir, false).build();
        List<ToolDefinition> tools = productionTools(workDir);

        int systemTokens = meter.estimateMessage(systemMsg);
        int toolsTokens = meter.estimateTools(tools);
        int safetyReserve = (int) Math.ceil(profile.contextWindow() * profile.safetyReserveRatio());
        int outputReserve = profile.maxOutputTokens();

        List<Message> history = new ArrayList<>();
        history.add(new Message(Role.USER, "请阅读 src 下的日志与源码，定位并修复超时 bug。"));

        List<Message> stablePrefix = List.of();
        int stableSessionCount = 0;
        long naiveCum = 0;
        long harnessCum = 0;
        int compactJumps = 0;
        int lastNaive = 0;
        int lastHarness = 0;
        int firstDropTurn = -1;

        for (int turn = 1; turn <= TURNS; turn++) {
            appendToolTurn(history, turn, TOOL_PAYLOAD_CHARS);

            List<Message> naive = new ArrayList<>(1 + history.size());
            naive.add(systemMsg);
            naive.addAll(history);
            int naiveTokens = meter.estimatePromptTokens(naive, tools);

            Fresh built = assemble(
                    systemMsg, history, tools, stablePrefix, stableSessionCount,
                    budget, meter, compactor);
            if (built.jumped()) {
                compactJumps++;
            }
            stablePrefix = built.context();
            stableSessionCount = history.size();
            int harnessTokens = meter.estimatePromptTokens(built.context(), tools);

            naiveCum += naiveTokens;
            harnessCum += harnessTokens;
            lastNaive = naiveTokens;
            lastHarness = harnessTokens;
            if (firstDropTurn < 0 && harnessTokens < naiveTokens) {
                firstDropTurn = turn;
            }
        }

        return new Result(
                profile.contextWindow(),
                outputReserve,
                safetyReserve,
                budget.inputBudget(),
                budget.hardLimit(),
                systemTokens,
                toolsTokens,
                tools.size(),
                TURNS,
                TOOL_PAYLOAD_CHARS,
                naiveCum,
                harnessCum,
                lastNaive,
                lastHarness,
                compactJumps,
                firstDropTurn);
    }

    private static List<ToolDefinition> productionTools(String workDir) {
        DefaultRegistry registry = DefaultRegistry.newRegistry();
        registry.register(new ReadFileTool(workDir));
        registry.register(new BashTool(workDir));
        registry.register(new WriteFileTool(workDir));
        registry.register(new EditFileTool(workDir));
        registry.register(new TodoWriteTool(workDir));
        Blackboard board = new Blackboard();
        registry.register(new PostBoardTool(board));
        registry.register(new ReadBoardTool(board));

        DefaultRegistry readOnly = DefaultRegistry.newRegistry();
        readOnly.register(new ReadFileTool(workDir));
        readOnly.register(new ReadBoardTool(board));
        readOnly.register(new PostBoardTool(board));
        AgentRunnerStub stub = new AgentRunnerStub();
        registry.register(new SubagentTool(stub, readOnly, null));
        registry.register(new ParallelSubagentTool(stub, readOnly, null));
        return registry.getAvailableTools();
    }

    private static Fresh assemble(
            Message systemMsg,
            List<Message> sessionHistory,
            List<ToolDefinition> tools,
            List<Message> stablePrefix,
            int stableSessionCount,
            TokenBudget budget,
            TokenMeter meter,
            Compactor compactor) {
        List<Message> context;
        if (stablePrefix.isEmpty()) {
            context = freshContext(systemMsg, sessionHistory, tools, budget, meter);
        } else if (stableSessionCount >= sessionHistory.size()) {
            context = stablePrefix;
        } else {
            List<Message> delta = sessionHistory.subList(stableSessionCount, sessionHistory.size());
            context = new ArrayList<>(stablePrefix.size() + delta.size());
            context.addAll(stablePrefix);
            context.addAll(delta);
        }

        int estimated = meter.estimatePromptTokens(context, tools);
        boolean jumped = estimated >= budget.hardLimit();
        if (jumped) {
            context = compactor.compactHardJump(context, budget, meter, tools, null);
        }
        return new Fresh(List.copyOf(context), jumped);
    }

    private static List<Message> freshContext(
            Message systemMsg,
            List<Message> sessionHistory,
            List<ToolDefinition> tools,
            TokenBudget budget,
            TokenMeter meter) {
        int systemCost = meter.estimateMessage(systemMsg);
        int toolsCost = meter.estimateTools(tools);
        int workingBudget = Math.max(64, budget.hardLimit() - systemCost - toolsCost);
        List<Message> working = WorkingMemory.select(
                sessionHistory, workingBudget, Loop.WORKING_MEMORY_MAX_MESSAGES, meter);
        List<Message> context = new ArrayList<>(1 + working.size());
        context.add(systemMsg);
        context.addAll(working);
        return context;
    }

    private static void appendToolTurn(List<Message> history, int turn, int payloadChars) {
        String callId = "call_" + turn;
        history.add(new Message(
                Role.ASSISTANT,
                "读取片段 " + turn,
                List.of(new ToolCall(
                        callId,
                        "read_file",
                        JsonNodeFactory.instance.objectNode().put("path", "src/Log" + turn + ".java"))),
                null));
        history.add(new Message(
                Role.USER,
                "package demo;\nclass Log" + turn + " {\n" + "x".repeat(payloadChars) + "\n}\n",
                null,
                callId));
    }

    private static void print(String label, Result r) {
        System.out.printf(
                "%n[LongSessionToken] %s%n"
                        + "  口径 window=%d outputReserve=%d safetyReserve=%d inputBudget=%d hard=%d%n"
                        + "  systemTokens=%d toolsTokens=%d toolCount=%d turns=%d payloadChars=%d%n"
                        + "  naiveCum=%d harnessCum=%d dropCum=%.1f%%%n"
                        + "  lastNaive=%d lastHarness=%d dropLast=%.1f%%%n"
                        + "  compactJumps=%d firstDropTurn=%d%n"
                        + "  每轮固定开销(system+tools)=%d，占末轮 naive=%.1f%%%n",
                label,
                r.contextWindow(),
                r.outputReserve(),
                r.safetyReserve(),
                r.inputBudget(),
                r.hardLimit(),
                r.systemTokens(),
                r.toolsTokens(),
                r.toolCount(),
                r.turns(),
                r.payloadChars(),
                r.naiveCumulative(),
                r.harnessCumulative(),
                r.cumulativeDropPct(),
                r.lastNaive(),
                r.lastHarness(),
                r.lastDropPct(),
                r.compactJumps(),
                r.firstDropTurn(),
                r.systemTokens() + r.toolsTokens(),
                r.lastNaive() == 0 ? 0.0
                        : 100.0 * (r.systemTokens() + r.toolsTokens()) / r.lastNaive());
    }

    private record Fresh(List<Message> context, boolean jumped) {
    }

    private static final class AgentRunnerStub implements com.javaagentharness.tools.AgentRunner {
        @Override
        public com.javaagentharness.schema.SubagentReport runSub(
                com.javaagentharness.context.RequestContext context,
                String taskPrompt,
                Registry readOnlyRegistry,
                Object reporter) {
            throw new UnsupportedOperationException("benchmark does not spawn");
        }
    }

    record Result(
            int contextWindow,
            int outputReserve,
            int safetyReserve,
            int inputBudget,
            int hardLimit,
            int systemTokens,
            int toolsTokens,
            int toolCount,
            int turns,
            int payloadChars,
            long naiveCumulative,
            long harnessCumulative,
            int lastNaive,
            int lastHarness,
            int compactJumps,
            int firstDropTurn
    ) {
        double cumulativeDropPct() {
            if (naiveCumulative <= 0) {
                return 0;
            }
            return (1.0 - (double) harnessCumulative / (double) naiveCumulative) * 100.0;
        }

        double lastDropPct() {
            if (lastNaive <= 0) {
                return 0;
            }
            return (1.0 - (double) lastHarness / (double) lastNaive) * 100.0;
        }
    }
}
