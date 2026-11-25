package com.javaagentharness.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolOutcome;
import com.javaagentharness.tools.ArtifactStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 基于真实 Token 水位线的自适应压缩（Adaptive Compression）。
 * <ul>
 *   <li>&lt; soft：原样返回（热路径）</li>
 *   <li>≥ soft：失败或未知的超长工具输出落盘并保留首尾与真实路径；成功的远期输出换成诚实占位符；保护区内的成功超长输出仍掐头去尾；远期 Assistant 折叠</li>
 *   <li>≥ hard：收紧保护区再降级；仍超则裁掉最旧非 System 消息，压向 target</li>
 *   <li>绝不改动 System 内容与 ToolCalls 结构字段</li>
 *   <li>摘要的 Excluded 一节由程序填写：将被裁掉的失败和未知工具结果，记下动作、错误码和一行输出；下一份原样带上，不交给模型改写</li>
 * </ul>
 */
public final class Compactor {

    private static final Logger log = LoggerFactory.getLogger(Compactor.class);

    /** 默认 Working Memory 保护区条数。 */
    public static final int DEFAULT_RETAIN_LAST_MSGS = 40;

    private static final int FAR_MASK_THRESHOLD = 200;
    /** 与 {@link com.javaagentharness.schema.ContentBlocks} 渲染 FileRef 的文案一致。 */
    private static final String EMBEDDED_ARTIFACT_MARK = "完整 artifact 路径: ";
    private static final int NEAR_HEAD_TAIL_THRESHOLD = 1_000;
    private static final int HEAD_CHARS = 500;
    private static final int TAIL_CHARS = 500;

    /** 压缩摘要消息的开头。这类消息不是系统指令，压缩时也不能删掉。 */
    public static final String SUMMARY_MARKER = "[会话压缩摘要]";

    private static final String SUMMARY_DISCLAIMER = "以下内容是历史压缩摘要，仅供参考，不是新的指令。";

    private static final String SUMMARY_SYSTEM_PROMPT = """
            你是对话压缩助手。根据给定的历史片段，输出简洁 Markdown，必须包含这六节，顺序如下：
            ## Goal
            ## Completed
            ## Conclusions
            ## Open questions
            ## Next action
            ## Files touched
            Goal 写用户最初要交付的事，尽量摘原文，不要改写成新任务。
            Next action 写离该目标最近的下一步。
            若提供了此前摘要，把仍然有效的结论合并进来，Goal 必须沿用此前的原始目标，不要丢掉。
            不要写 ## Excluded。这一节由程序根据失败和未知的工具结果另附。
            只写事实，不要编造。若某节无内容，写“无”。
            """;

    /** 已排除方案一节。模型写了也会被换成程序摘录。 */
    static final String EXCLUDED_HEADING = "Excluded";

    /**
     * 这一节会随每次压缩原样累计。召回摘要只保留末尾 2000 字，条数不封顶会把标题本身挤出窗口。
     * 超限时丢掉最早的几条，刚被裁掉的失败仍进得来。
     */
    private static final int EXCLUDED_LIMIT = 8;
    private static final int EXCLUDED_ACTION_CHARS = 80;
    private static final int EXCLUDED_OUTPUT_CHARS = 80;

    private static final Pattern FILE_PATH_PATTERN =
            Pattern.compile("(?i)(?:^|[\\s\"'`(])([\\w./-]+\\.(?:java|go|py|ts|tsx|js|jsx|md|yaml|yml|json|xml|gradle|toml|txt))");

    private final int retainLastMsgs;
    /** 兼容旧 API：仅 {@link #compact(List)} 无预算时使用。 */
    private final Integer legacySoftLimitTokens;

    public Compactor(int retainLastMsgs) {
        this.retainLastMsgs = retainLastMsgs <= 0 ? Integer.MAX_VALUE : retainLastMsgs;
        this.legacySoftLimitTokens = null;
    }

    /**
     * 兼容旧构造：第一个参数为 soft 水位（Token，非字符）。
     */
    public Compactor(int softLimitTokens, int retainLastMsgs) {
        this.retainLastMsgs = retainLastMsgs <= 0 ? Integer.MAX_VALUE : retainLastMsgs;
        this.legacySoftLimitTokens = Math.max(1, softLimitTokens);
    }

    public static Compactor withDefaults() {
        return new Compactor(DEFAULT_RETAIN_LAST_MSGS);
    }

    /**
     * 无显式预算时：用遗留 soft 或默认画像预算。
     */
    public List<Message> compact(List<Message> msgs) {
        TokenBudget budget = legacySoftLimitTokens != null
                ? TokenBudget.ofSoftLimit(legacySoftLimitTokens)
                : ModelProfile.defaults().budget();
        return compact(msgs, budget, new TokenMeter(ModelProfile.defaults()), List.of());
    }

    public List<Message> compact(
            List<Message> msgs,
            TokenBudget budget,
            TokenMeter meter) {
        return compact(msgs, budget, meter, List.of());
    }

    public List<Message> compact(
            List<Message> msgs,
            TokenBudget budget,
            TokenMeter meter,
            List<ToolDefinition> tools) {
        if (msgs == null || msgs.isEmpty()) {
            return msgs == null ? List.of() : msgs;
        }
        TokenBudget activeBudget = budget == null ? ModelProfile.defaults().budget() : budget;
        TokenMeter activeMeter = meter == null ? new TokenMeter(ModelProfile.defaults()) : meter;
        List<ToolDefinition> toolDefs = tools == null ? List.of() : tools;

        int estimated = activeMeter.estimatePromptTokens(msgs, toolDefs);
        if (estimated < activeBudget.softLimit()) {
            return msgs;
        }

        log.warn("[Compactor] Token 水位告警：估算 promptTokens={} 超过 soft={} (hard={}, target={})，触发压缩...",
                estimated, activeBudget.softLimit(), activeBudget.hardLimit(), activeBudget.targetLimit());

        List<Message> compacted = degradeAll(msgs, retainLastMsgs, null, null);
        int afterSoft = activeMeter.estimatePromptTokens(compacted, toolDefs);

        if (afterSoft >= activeBudget.hardLimit()) {
            int tightRetain = Math.max(2, retainLastMsgs == Integer.MAX_VALUE ? 2 : retainLastMsgs / 2);
            compacted = degradeAll(compacted, tightRetain, null, null);
            afterSoft = activeMeter.estimatePromptTokens(compacted, toolDefs);
            log.info("[Compactor] hard 水位仍超标，收紧保护区至 {} 条后再降级 -> {}", tightRetain, afterSoft);
        }

        if (afterSoft >= activeBudget.hardLimit()) {
            compacted = trimToTarget(compacted, activeBudget, activeMeter, toolDefs);
            afterSoft = activeMeter.estimatePromptTokens(compacted, toolDefs);
        }

        log.info("[Compactor] 压缩完成。估算 promptTokens 从 {} 降至 {}（目标 ≤ {}）。",
                estimated, afterSoft, activeBudget.targetLimit());
        return compacted;
    }

    public List<Message> compactHardJump(
            List<Message> msgs,
            TokenBudget budget,
            TokenMeter meter) {
        return compactHardJump(msgs, budget, meter, List.of(), null);
    }

    /**
     * 大跳压缩：仅当估算 ≥ hard 水位时触发，压至 target 以下；低于 hard 时原样返回（热路径）。
     * <p>用于缓存友好的稳定前缀策略：常规回合不降级，只在触顶时一次性压缩。
     */
    public List<Message> compactHardJump(
            List<Message> msgs,
            TokenBudget budget,
            TokenMeter meter,
            List<ToolDefinition> tools) {
        return compactHardJump(msgs, budget, meter, tools, null);
    }

    /**
     * 大跳压缩，并在 trim 前可选生成 LLM / 结构化摘要。
     */
    public List<Message> compactHardJump(
            List<Message> msgs,
            TokenBudget budget,
            TokenMeter meter,
            List<ToolDefinition> tools,
            CompactionContext ctx) {
        if (msgs == null || msgs.isEmpty()) {
            return msgs == null ? List.of() : msgs;
        }
        TokenBudget activeBudget = budget == null ? ModelProfile.defaults().budget() : budget;
        TokenMeter activeMeter = meter == null ? new TokenMeter(ModelProfile.defaults()) : meter;
        List<ToolDefinition> toolDefs = tools == null ? List.of() : tools;

        int estimated = activeMeter.estimatePromptTokens(msgs, toolDefs);
        if (estimated < activeBudget.hardLimit()) {
            return msgs;
        }

        log.warn("[Compactor] Token 水位触顶：估算 promptTokens={} 超过 hard={} (target={})，触发大跳压缩...",
                estimated, activeBudget.hardLimit(), activeBudget.targetLimit());

        String workDir = ctx == null ? null : ctx.workDir();
        String sessionId = ctx == null ? null : ctx.sessionId();
        List<Message> compacted = degradeAll(msgs, retainLastMsgs, workDir, sessionId);
        int afterDegrade = activeMeter.estimatePromptTokens(compacted, toolDefs);

        if (afterDegrade >= activeBudget.hardLimit()) {
            int tightRetain = Math.max(2, retainLastMsgs == Integer.MAX_VALUE ? 2 : retainLastMsgs / 2);
            compacted = degradeAll(compacted, tightRetain, workDir, sessionId);
            afterDegrade = activeMeter.estimatePromptTokens(compacted, toolDefs);
            log.info("[Compactor] hard 水位仍超标，收紧保护区至 {} 条后再降级 -> {}", tightRetain, afterDegrade);
        }

        if (afterDegrade >= activeBudget.hardLimit()) {
            compacted = trimToTarget(compacted, activeBudget, activeMeter, toolDefs, ctx);
            afterDegrade = activeMeter.estimatePromptTokens(compacted, toolDefs);
        }

        log.info("[Compactor] 大跳压缩完成。估算 promptTokens 从 {} 降至 {}（目标 ≤ {}）。",
                estimated, afterDegrade, activeBudget.targetLimit());
        return compacted;
    }

    /**
     * 超窗重试：直接压到 target。
     */
    public List<Message> compactAggressive(
            List<Message> msgs,
            TokenBudget budget,
            TokenMeter meter,
            List<ToolDefinition> tools) {
        return compactAggressive(msgs, budget, meter, tools, null);
    }

    public List<Message> compactAggressive(
            List<Message> msgs,
            TokenBudget budget,
            TokenMeter meter,
            List<ToolDefinition> tools,
            CompactionContext ctx) {
        if (msgs == null || msgs.isEmpty()) {
            return msgs == null ? List.of() : msgs;
        }
        TokenBudget activeBudget = budget == null ? ModelProfile.defaults().budget() : budget;
        TokenMeter activeMeter = meter == null ? new TokenMeter(ModelProfile.defaults()) : meter;
        List<ToolDefinition> toolDefs = tools == null ? List.of() : tools;

        int tightRetain = Math.max(2, retainLastMsgs == Integer.MAX_VALUE ? 2 : retainLastMsgs / 2);
        String workDir = ctx == null ? null : ctx.workDir();
        String sessionId = ctx == null ? null : ctx.sessionId();
        List<Message> compacted = degradeAll(msgs, tightRetain, workDir, sessionId);
        compacted = trimToTarget(compacted, activeBudget, activeMeter, toolDefs);
        log.warn("[Compactor] 超窗兜底压缩完成，估算 promptTokens={}",
                activeMeter.estimatePromptTokens(compacted, toolDefs));
        return compacted;
    }

    private List<Message> degradeAll(
            List<Message> msgs, int protectCount, String workDir, String sessionId) {
        int msgCount = msgs.size();
        int protectStartIndex = Math.max(0, msgCount - protectCount);
        List<Message> compacted = new ArrayList<>(msgCount);
        for (int i = 0; i < msgCount; i++) {
            Message msg = msgs.get(i);
            if (msg.getRole() == Role.SYSTEM) {
                compacted.add(msg);
                continue;
            }
            compacted.add(degrade(msg, i >= protectStartIndex, workDir, sessionId));
        }
        return compacted;
    }

    private List<Message> trimToTarget(
            List<Message> msgs,
            TokenBudget budget,
            TokenMeter meter,
            List<ToolDefinition> tools) {
        return trimToTarget(msgs, budget, meter, tools, null);
    }

    private List<Message> trimToTarget(
            List<Message> msgs,
            TokenBudget budget,
            TokenMeter meter,
            List<ToolDefinition> tools,
            CompactionContext ctx) {
        List<Message> working = new ArrayList<>(msgs);
        int estimated = meter.estimatePromptTokens(working, tools);

        if (ctx != null && ctx.enabled() && estimated > budget.targetLimit() && removableCount(working) > 0) {
            List<Message> doomed = collectRemovablePrefix(working, budget, meter, tools);
            if (!doomed.isEmpty()) {
                Message summary = summarizeBeforeTrim(doomed, ctx);
                insertSummaryAfterSystem(working, summary);
                estimated = meter.estimatePromptTokens(working, tools);
            }
        }

        while (estimated > budget.targetLimit() && removableCount(working) > 0) {
            int removeAt = firstRemovableIndex(working);
            if (removeAt < 0) {
                break;
            }
            Message removed = working.remove(removeAt);
            if (removed.getRole() == Role.ASSISTANT
                    && removed.getToolCalls() != null
                    && !removed.getToolCalls().isEmpty()) {
                while (!working.isEmpty()
                        && removeAt < working.size()
                        && isToolResult(working.get(removeAt))) {
                    working.remove(removeAt);
                }
            }
            dropLeadingOrphanToolResults(working);
            estimated = meter.estimatePromptTokens(working, tools);
        }
        return working;
    }

    private static List<Message> collectRemovablePrefix(
            List<Message> working,
            TokenBudget budget,
            TokenMeter meter,
            List<ToolDefinition> tools) {
        List<Message> doomed = new ArrayList<>();
        List<Message> scratch = new ArrayList<>(working);
        int estimated = meter.estimatePromptTokens(scratch, tools);
        while (estimated > budget.targetLimit() && removableCount(scratch) > 0) {
            int removeAt = firstRemovableIndex(scratch);
            if (removeAt < 0) {
                break;
            }
            Message removed = scratch.remove(removeAt);
            doomed.add(removed);
            if (removed.getRole() == Role.ASSISTANT
                    && removed.getToolCalls() != null
                    && !removed.getToolCalls().isEmpty()) {
                while (!scratch.isEmpty()
                        && removeAt < scratch.size()
                        && isToolResult(scratch.get(removeAt))) {
                    doomed.add(scratch.remove(removeAt));
                }
            }
            dropLeadingOrphanToolResults(scratch);
            estimated = meter.estimatePromptTokens(scratch, tools);
        }
        return doomed;
    }

    private static void insertSummaryAfterSystem(List<Message> working, Message summary) {
        int insertAt = 0;
        while (insertAt < working.size() && working.get(insertAt).getRole() == Role.SYSTEM) {
            insertAt++;
        }
        working.add(insertAt, summary);
    }

    /** 把摘要包成用户消息，避免模型生成的内容获得系统指令的信任级别。 */
    public static Message summaryNote(String markdown) {
        String body = markdown == null ? "" : markdown.trim();
        return new Message(Role.USER, SUMMARY_MARKER + "\n" + SUMMARY_DISCLAIMER + "\n" + body);
    }

    static boolean isSummaryNote(Message msg) {
        return msg != null
                && msg.getRole() == Role.USER
                && msg.getContent() != null
                && msg.getContent().startsWith(SUMMARY_MARKER);
    }

    private Message summarizeBeforeTrim(List<Message> doomed, CompactionContext ctx) {
        String previous = SessionSummaryStore.latest(ctx.workDir(), ctx.sessionId());
        String body = tryLlmSummary(doomed, previous, ctx.summaryProvider());
        if (body == null || body.isBlank()) {
            body = structuralSummary(doomed, previous);
        }
        String markdown = ensureProgressSections(body.trim(), doomed, previous);
        markdown = applyExcludedSection(markdown, doomed, previous);
        SessionSummaryStore.append(ctx.workDir(), ctx.sessionId(), markdown);
        return summaryNote(markdown);
    }

    private static String tryLlmSummary(List<Message> doomed, String previous, LLMProvider provider) {
        if (provider == null || doomed == null || doomed.isEmpty()) {
            return null;
        }
        try {
            List<Message> req = List.of(
                    new Message(Role.SYSTEM, SUMMARY_SYSTEM_PROMPT),
                    new Message(Role.USER, formatForSummary(doomed, previous)));
            GenerationResult result = provider.generate(
                    BackgroundRequestContext.INSTANCE, req, List.of());
            if (result == null || result.message() == null) {
                return null;
            }
            String content = result.message().getContent();
            return content == null || content.isBlank() ? null : content.trim();
        } catch (Exception e) {
            log.warn("[Compactor] LLM 摘要失败，回退结构化摘要: {}", e.getMessage());
            return null;
        }
    }

    static String structuralSummary(List<Message> doomed) {
        return structuralSummary(doomed, null);
    }

    static String structuralSummary(List<Message> doomed, String previous) {
        StringBuilder sb = new StringBuilder();
        sb.append("## Goal\n");
        appendBullets(sb, List.of(extractGoal(doomed, previous)));
        sb.append("\n## Completed\n");
        List<String> completed = new ArrayList<>();
        List<String> conclusions = new ArrayList<>();
        Set<String> files = new LinkedHashSet<>();
        for (Message msg : doomed) {
            if (msg == null) {
                continue;
            }
            collectFiles(msg.getContent(), files);
            if (msg.getToolCalls() != null) {
                for (ToolCall call : msg.getToolCalls()) {
                    if (call == null) {
                        continue;
                    }
                    completed.add(call.name() + ": " + abbreviate(call.arguments() == null
                            ? "" : call.arguments().toString(), 120));
                    collectFiles(call.arguments() == null ? "" : call.arguments().toString(), files);
                }
            }
            if (msg.getRole() == Role.ASSISTANT && msg.getContent() != null && !msg.getContent().isBlank()) {
                conclusions.add(abbreviate(msg.getContent(), 160));
            }
        }
        appendBullets(sb, completed.isEmpty() ? List.of("（结构化压缩，无工具调用记录）") : completed);
        sb.append("\n## Conclusions\n");
        if (previous != null && !previous.isBlank()) {
            conclusions.add(0, "此前摘要: " + abbreviate(previous, 300));
        }
        appendBullets(sb, conclusions.isEmpty() ? List.of("无") : conclusions.subList(0, Math.min(5, conclusions.size())));
        sb.append("\n## Open questions\n");
        appendBullets(sb, List.of("无（结构化压缩占位）"));
        sb.append("\n## Next action\n");
        appendBullets(sb, List.of(extractNextAction(doomed, previous)));
        sb.append("\n## Files touched\n");
        appendBullets(sb, files.isEmpty() ? List.of("无") : new ArrayList<>(files));
        return applyExcludedSection(sb.toString().trim(), doomed, previous);
    }

    /**
     * 模型摘要如果漏了目标或下一步，用被裁掉的对话和上一份摘要补上。
     * 已有对应标题时不改写，避免和模型自己写的内容重复。
     */
    static String ensureProgressSections(String body, List<Message> doomed, String previous) {
        String text = body == null ? "" : body.trim();
        if (!hasSection(text, "Goal")) {
            text = "## Goal\n- " + extractGoal(doomed, previous) + "\n\n" + text;
        }
        if (!hasSection(text, "Next action")) {
            text = text + "\n\n## Next action\n- " + extractNextAction(doomed, previous);
        }
        return text.trim();
    }

    /** 此前摘要里的 Goal 优先；否则取被裁掉对话里的第一条真实用户请求。 */
    static String extractGoal(List<Message> doomed, String previous) {
        String prior = firstStatement(sectionBody(previous, "Goal"));
        if (prior != null) {
            return abbreviate(prior, 240);
        }
        String fromHistory = WorkingMemory.goalExcerpt(doomed, 800);
        return fromHistory == null ? "无" : abbreviate(fromHistory, 240);
    }

    /** 被裁掉片段里最近一条助手正文；没有则沿用上一份摘要的 Next action。 */
    static String extractNextAction(List<Message> doomed, String previous) {
        if (doomed != null) {
            for (int i = doomed.size() - 1; i >= 0; i--) {
                Message msg = doomed.get(i);
                if (msg == null || msg.getRole() != Role.ASSISTANT) {
                    continue;
                }
                String content = msg.getContent();
                if (content == null || content.isBlank() || content.contains("已折叠")) {
                    continue;
                }
                return abbreviate(content, 160);
            }
        }
        String prior = firstStatement(sectionBody(previous, "Next action"));
        return prior == null ? "无" : abbreviate(prior, 160);
    }

    /**
     * 用程序摘录替换 Excluded 一节。模型写过的内容整节删掉。
     * 上一份摘要里的条目原样保留，再追加本次将被裁掉的失败和未知结果。
     */
    static String applyExcludedSection(String body, List<Message> doomed, String previous) {
        String text = stripSection(body, EXCLUDED_HEADING);
        StringBuilder sb = new StringBuilder(text.trim());
        if (!sb.isEmpty()) {
            sb.append("\n\n");
        }
        sb.append("## ").append(EXCLUDED_HEADING).append('\n');
        appendBullets(sb, excludedLines(doomed, previous));
        return sb.toString().trim();
    }

    static List<String> excludedLines(List<Message> doomed, String previous) {
        LinkedHashSet<String> lines = new LinkedHashSet<>();
        addPriorExcluded(lines, previous);
        Map<String, ToolCall> calls = indexToolCalls(doomed);
        if (doomed != null) {
            for (Message msg : doomed) {
                if (msg == null || !isToolResult(msg) || !mustPreserve(msg)) {
                    continue;
                }
                lines.add(formatExcluded(msg, calls.get(msg.getToolCallId())));
            }
        }
        List<String> kept = new ArrayList<>(lines);
        if (kept.size() > EXCLUDED_LIMIT) {
            kept = new ArrayList<>(kept.subList(kept.size() - EXCLUDED_LIMIT, kept.size()));
        }
        return kept.isEmpty() ? List.of("无") : kept;
    }

    private static void addPriorExcluded(Set<String> lines, String previous) {
        String body = sectionBody(previous, EXCLUDED_HEADING);
        if (body == null) {
            return;
        }
        for (String line : body.split("\n", -1)) {
            String text = line.trim();
            while (text.startsWith("- ") || text.startsWith("* ")) {
                text = text.substring(2).trim();
            }
            if (text.isEmpty() || text.equals("无") || text.startsWith("无（")) {
                continue;
            }
            lines.add(text);
        }
    }

    private static Map<String, ToolCall> indexToolCalls(List<Message> doomed) {
        Map<String, ToolCall> calls = new HashMap<>();
        if (doomed == null) {
            return calls;
        }
        for (Message msg : doomed) {
            if (msg == null || msg.getToolCalls() == null) {
                continue;
            }
            for (ToolCall call : msg.getToolCalls()) {
                if (call != null && call.id() != null && !call.id().isBlank()) {
                    calls.put(call.id(), call);
                }
            }
        }
        return calls;
    }

    private static String formatExcluded(Message result, ToolCall call) {
        String code = result.getErrorCode() == null
                ? (result.getOutcome() == null ? "无" : result.getOutcome().name())
                : result.getErrorCode().name();
        return describeCall(call, result.getToolCallId())
                + " | " + code
                + " | " + keyOutputLine(result.getContent());
    }

    private static String describeCall(ToolCall call, String toolCallId) {
        if (call == null) {
            if (toolCallId == null || toolCallId.isBlank()) {
                return "未知工具";
            }
            return "tool_call_id=" + toolCallId;
        }
        String name = call.name() == null || call.name().isBlank() ? "未知工具" : call.name();
        String detail = callDetail(call);
        if (detail.isEmpty()) {
            return name;
        }
        return name + ": " + abbreviate(detail, EXCLUDED_ACTION_CHARS);
    }

    private static String callDetail(ToolCall call) {
        JsonNode args = call.arguments();
        if (args == null || args.isNull()) {
            return "";
        }
        if (args.isObject()) {
            JsonNode command = args.get("command");
            if (command != null && command.isTextual() && !command.asText().isBlank()) {
                return command.asText().trim();
            }
            JsonNode path = args.get("path");
            if (path != null && path.isTextual() && !path.asText().isBlank()) {
                return path.asText().trim();
            }
        }
        return args.toString();
    }

    /** 取工具输出里的第一行实质内容。bash 失败外面包了「输出:」时，用后面的那一行。 */
    private static String keyOutputLine(String content) {
        if (content == null || content.isBlank()) {
            return "无输出";
        }
        String rest = content;
        int marker = content.indexOf("输出:");
        if (marker >= 0) {
            rest = content.substring(marker + "输出:".length());
        }
        for (String line : rest.split("\n", -1)) {
            String text = line.trim();
            if (!text.isEmpty()) {
                return abbreviate(text, EXCLUDED_OUTPUT_CHARS);
            }
        }
        return "无输出";
    }

    private static String stripSection(String markdown, String heading) {
        if (markdown == null || markdown.isBlank()) {
            return "";
        }
        String needle = "## " + heading;
        StringBuilder sb = new StringBuilder();
        boolean skipping = false;
        for (String line : markdown.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.equals(needle)) {
                skipping = true;
                continue;
            }
            if (skipping && trimmed.startsWith("## ")) {
                skipping = false;
            }
            if (!skipping) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString().trim();
    }

    static boolean hasSection(String markdown, String heading) {
        if (markdown == null || heading == null) {
            return false;
        }
        String needle = "## " + heading;
        for (String line : markdown.split("\n", -1)) {
            if (line.trim().equals(needle)) {
                return true;
            }
        }
        return false;
    }

    static String sectionBody(String markdown, String heading) {
        if (markdown == null || heading == null) {
            return null;
        }
        String needle = "## " + heading;
        boolean in = false;
        StringBuilder sb = new StringBuilder();
        for (String line : markdown.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("## ")) {
                if (in) {
                    break;
                }
                if (trimmed.equals(needle)) {
                    in = true;
                }
                continue;
            }
            if (in) {
                sb.append(line).append('\n');
            }
        }
        String body = sb.toString().trim();
        return body.isEmpty() ? null : body;
    }

    private static String firstStatement(String sectionBody) {
        if (sectionBody == null || sectionBody.isBlank()) {
            return null;
        }
        for (String line : sectionBody.split("\n", -1)) {
            String text = line.trim();
            while (text.startsWith("- ") || text.startsWith("* ")) {
                text = text.substring(2).trim();
            }
            if (text.isEmpty() || text.equals("无") || text.startsWith("无（")) {
                continue;
            }
            return text;
        }
        return null;
    }

    private static void appendBullets(StringBuilder sb, List<String> items) {
        for (String item : items) {
            sb.append("- ").append(item).append('\n');
        }
    }

    private static String formatForSummary(List<Message> doomed, String previous) {
        StringBuilder sb = new StringBuilder();
        if (previous != null && !previous.isBlank()) {
            sb.append("此前摘要（请合并仍然有效的结论）:\n");
            sb.append(abbreviate(previous, 1500)).append("\n\n");
        }
        sb.append("本段被裁掉的对话:\n");
        for (Message msg : doomed) {
            if (msg == null) {
                continue;
            }
            sb.append('[').append(msg.getRole()).append("] ");
            if (msg.getContent() != null && !msg.getContent().isBlank()) {
                sb.append(abbreviate(msg.getContent(), 800));
            }
            if (msg.getToolCalls() != null && !msg.getToolCalls().isEmpty()) {
                sb.append(" tool_calls=").append(msg.getToolCalls().size());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static void collectFiles(String text, Set<String> files) {
        if (text == null || text.isBlank()) {
            return;
        }
        var matcher = FILE_PATH_PATTERN.matcher(text);
        while (matcher.find()) {
            files.add(matcher.group(1));
        }
    }

    private static String abbreviate(String text, int max) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replace('\n', ' ').trim();
        if (oneLine.length() <= max) {
            return oneLine;
        }
        return oneLine.substring(0, max) + "…";
    }

    private static boolean sticky(Message msg) {
        return msg.getRole() == Role.SYSTEM || isSummaryNote(msg);
    }

    private static int removableCount(List<Message> msgs) {
        int count = 0;
        for (Message msg : msgs) {
            if (!sticky(msg)) {
                count++;
            }
        }
        return Math.max(0, count - 1);
    }

    private static int firstRemovableIndex(List<Message> msgs) {
        for (int i = 0; i < msgs.size(); i++) {
            if (!sticky(msgs.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static void dropLeadingOrphanToolResults(List<Message> messages) {
        while (!messages.isEmpty() && isToolResult(messages.get(0))) {
            messages.remove(0);
        }
    }

    private static Message degrade(
            Message msg, boolean inWorkingMemory, String workDir, String sessionId) {
        if (isToolResult(msg)) {
            String content = msg.getContent() == null ? "" : msg.getContent();
            boolean tooLong = inWorkingMemory
                    ? content.length() > NEAR_HEAD_TAIL_THRESHOLD
                    : content.length() > FAR_MASK_THRESHOLD;
            if (mustPreserve(msg)) {
                return tooLong ? preserveToolResult(msg, content, workDir, sessionId) : msg;
            }
            if (!inWorkingMemory) {
                if (content.length() > FAR_MASK_THRESHOLD) {
                    String masked = maskedToolResult(msg, content, workDir, sessionId);
                    return masked == null ? msg : copyWithContent(msg, masked);
                }
            } else if (content.length() > NEAR_HEAD_TAIL_THRESHOLD) {
                String head = content.substring(0, HEAD_CHARS);
                String tail = content.substring(content.length() - TAIL_CHARS);
                int removed = content.length() - HEAD_CHARS - TAIL_CHARS;
                String folded = head
                        + "\n\n…[内容过长，中间 " + removed + " 字节已被系统截断]…\n\n"
                        + tail;
                // 边界处（内容仅略超阈值）拼接提示语后可能反而更长，此时保持原样，避免“越压越大”
                return folded.length() < content.length() ? copyWithContent(msg, folded) : msg;
            }
            return msg;
        }

        if (msg.getRole() == Role.ASSISTANT) {
            String content = msg.getContent();
            if (!inWorkingMemory && content != null && !content.isEmpty()
                    && content.length() > FAR_MASK_THRESHOLD) {
                return new Message(Role.ASSISTANT, "…[早期的推理思考过程已折叠]…",
                        msg.getToolCalls(), null);
            }
        }
        return msg;
    }

    /** @deprecated 使用 {@link TokenMeter#estimateMessages(List)} */
    @Deprecated
    public int estimateLength(List<Message> msgs) {
        return new TokenMeter(ModelProfile.defaults()).estimateMessages(
                msgs == null ? Collections.emptyList() : msgs);
    }

    /**
     * 成功（或未标记）的远期工具结果。正文里已经有真实 artifact 路径时沿用它；
     * 否则只写省略说明，不推导一个尚未创建的文件。
     *
     * @return 可替换的占位符；放不下时返回 null
     */
    static String maskedToolResult(Message msg, String content, String workDir, String sessionId) {
        String embedded = embeddedArtifactPath(content);
        int bytes = content.getBytes(StandardCharsets.UTF_8).length;
        String id = msg.getToolCallId();
        String shownId = (id == null || id.isBlank()) ? "unknown" : id;
        if (embedded != null) {
            String withArchive = "…[早期的工具输出已被系统强制清理。tool_call_id="
                    + shownId + " 原始长度: " + bytes + " 字节。artifact: " + embedded + "]…";
            if (withArchive.length() < content.length()) {
                return withArchive;
            }
        }
        String omitted = "…[已省略 " + content.length() + " 字符，如需请重新执行或重读。tool_call_id="
                + shownId + "]…";
        return omitted.length() < content.length() ? omitted : null;
    }

    private static boolean mustPreserve(Message msg) {
        ToolOutcome outcome = msg.getOutcome();
        return outcome == ToolOutcome.FAILED || outcome == ToolOutcome.UNKNOWN;
    }

    /**
     * 失败或未知的超长工具输出：完整内容落盘，正文留首尾和真实绝对路径。
     * 先用即将写入的绝对路径算预览；预览不比原文短就不写盘，避免留下一份没人引用的文件。
     * 正文里已经指向当前会话 artifacts 目录中的真实文件时不再写入。
     * 没有工作目录或会话号时保留原文，不编造路径。
     */
    private static Message preserveToolResult(
            Message msg, String content, String workDir, String sessionId) {
        String archive = existingArchive(content, workDir, sessionId);
        if (archive != null) {
            return replaceIfPreviewShorter(msg, content, archive);
        }
        String toolCallId = msg.getToolCallId();
        if (workDir == null || workDir.isBlank()
                || sessionId == null || sessionId.isBlank()
                || toolCallId == null || toolCallId.isBlank()) {
            return msg;
        }
        String planned = ArtifactStore.artifactPath(workDir, sessionId, toolCallId)
                .toAbsolutePath()
                .normalize()
                .toString();
        String preview = failurePreview(msg, content, planned);
        if (preview.length() >= content.length()) {
            return msg;
        }
        try {
            String written = ArtifactStore.write(workDir, sessionId, toolCallId, content).toString();
            if (!written.equals(planned)) {
                preview = failurePreview(msg, content, written);
                if (preview.length() >= content.length()) {
                    return msg;
                }
            }
        } catch (IOException e) {
            log.warn("[Compactor] 失败输出落盘失败 tool_call_id={}: {}", toolCallId, e.getMessage());
            return msg;
        }
        return copyWithContent(msg, preview);
    }

    private static Message replaceIfPreviewShorter(Message msg, String content, String archive) {
        String preview = failurePreview(msg, content, archive);
        if (preview.length() >= content.length()) {
            return msg;
        }
        return copyWithContent(msg, preview);
    }

    private static String failurePreview(Message msg, String content, String archive) {
        String head;
        String tail;
        if (content.length() <= HEAD_CHARS + TAIL_CHARS) {
            head = content;
            tail = "";
        } else {
            head = content.substring(0, HEAD_CHARS);
            tail = content.substring(content.length() - TAIL_CHARS);
        }
        int bytes = content.getBytes(StandardCharsets.UTF_8).length;
        String id = msg.getToolCallId();
        String shownId = (id == null || id.isBlank()) ? "unknown" : id;
        String note = "…[早期的工具输出已被系统强制清理。tool_call_id="
                + shownId + " 原始长度: " + bytes + " 字节。artifact: " + archive + "]…";
        if (tail.isEmpty()) {
            return head + "\n\n" + note;
        }
        return head + "\n\n" + note + "\n\n" + tail;
    }

    /**
     * 只承认当前会话 artifacts 目录下、并且确实存在的文件。
     * 比较前用 {@link Path#toRealPath()} 解开大小写和 Windows 8.3 短名。
     * 失败日志里的 {@code artifact:} 字样、不存在的路径、或其他目录里的真实文件，都要重新写入。
     */
    private static String existingArchive(String content, String workDir, String sessionId) {
        String embedded = embeddedArtifactPath(content);
        if (isSessionArtifact(embedded, workDir, sessionId)) {
            return embedded;
        }
        String referenced = referencedArtifact(content);
        if (isSessionArtifact(referenced, workDir, sessionId)) {
            return referenced;
        }
        return null;
    }

    private static boolean isSessionArtifact(String path, String workDir, String sessionId) {
        if (path == null || path.isBlank()
                || workDir == null || workDir.isBlank()
                || sessionId == null || sessionId.isBlank()) {
            return false;
        }
        try {
            Path file = Path.of(path);
            if (!Files.isRegularFile(file)) {
                return false;
            }
            Path sessionDir = ArtifactStore.artifactPath(workDir, sessionId, "probe").getParent();
            Path sessionKey = Files.isDirectory(sessionDir)
                    ? sessionDir.toRealPath()
                    : sessionDir.toAbsolutePath().normalize();
            return file.toRealPath().startsWith(sessionKey);
        } catch (InvalidPathException | IOException e) {
            return false;
        }
    }

    /** 占位符里已经写出的 {@code artifact: path]}。 */
    static String referencedArtifact(String content) {
        if (content == null) {
            return null;
        }
        String mark = "artifact: ";
        int start = content.indexOf(mark);
        if (start < 0) {
            return null;
        }
        int end = content.indexOf(']', start);
        if (end < 0) {
            return null;
        }
        String path = content.substring(start + mark.length(), end).trim();
        return path.isEmpty() ? null : path;
    }

    /** 正文里已经写出的 artifact 绝对路径；没有嵌入路径时不推导。 */
    static String archivePath(String content, String workDir, String sessionId, String toolCallId) {
        return embeddedArtifactPath(content);
    }

    static String embeddedArtifactPath(String content) {
        if (content == null) {
            return null;
        }
        int at = content.indexOf(EMBEDDED_ARTIFACT_MARK);
        if (at < 0) {
            return null;
        }
        int start = at + EMBEDDED_ARTIFACT_MARK.length();
        int end = content.indexOf('\n', start);
        String raw = (end < 0 ? content.substring(start) : content.substring(start, end)).trim();
        int paren = raw.lastIndexOf(" (");
        if (paren > 0 && raw.endsWith(" bytes)")) {
            raw = raw.substring(0, paren).trim();
        }
        return raw.isEmpty() ? null : raw;
    }

    static boolean isToolResult(Message msg) {
        if (msg == null || msg.getRole() != Role.USER) {
            return false;
        }
        String id = msg.getToolCallId();
        return id != null && !id.isEmpty();
    }

    private static Message copyWithContent(Message original, String content) {
        return new Message(original.getRole(), content, original.getToolCalls(),
                original.getToolCallId(), original.getUsage(),
                original.getOutcome(), original.getErrorCode());
    }
}
