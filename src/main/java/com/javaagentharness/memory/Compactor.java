package com.javaagentharness.memory;

import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 基于真实 Token 水位线的自适应压缩（Adaptive Compression）。
 * <ul>
 *   <li>&lt; soft：原样返回（热路径）</li>
 *   <li>≥ soft：远期 ToolResult 掩码；保护区超长 ToolResult 掐头去尾；远期 Assistant 折叠</li>
 *   <li>≥ hard：收紧保护区再降级；仍超则裁掉最旧非 System 消息，压向 target</li>
 *   <li>绝不改动 System 内容与 ToolCalls 结构字段</li>
 * </ul>
 */
public final class Compactor {

    private static final Logger log = LoggerFactory.getLogger(Compactor.class);

    /** 默认 Working Memory 保护区条数。 */
    public static final int DEFAULT_RETAIN_LAST_MSGS = 40;

    private static final int FAR_MASK_THRESHOLD = 200;
    private static final int NEAR_HEAD_TAIL_THRESHOLD = 1_000;
    private static final int HEAD_CHARS = 500;
    private static final int TAIL_CHARS = 500;

    private static final String SUMMARY_SYSTEM_PROMPT = """
            你是对话压缩助手。根据给定的历史片段，输出简洁 Markdown，包含四节：
            ## Completed
            ## Conclusions
            ## Open questions
            ## Files touched
            只写事实，不要编造。若某节无内容，写“无”。
            """;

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

        List<Message> compacted = degradeAll(msgs, retainLastMsgs);
        int afterSoft = activeMeter.estimatePromptTokens(compacted, toolDefs);

        if (afterSoft >= activeBudget.hardLimit()) {
            int tightRetain = Math.max(2, retainLastMsgs == Integer.MAX_VALUE ? 2 : retainLastMsgs / 2);
            compacted = degradeAll(compacted, tightRetain);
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

        List<Message> compacted = degradeAll(msgs, retainLastMsgs);
        int afterDegrade = activeMeter.estimatePromptTokens(compacted, toolDefs);

        if (afterDegrade >= activeBudget.hardLimit()) {
            int tightRetain = Math.max(2, retainLastMsgs == Integer.MAX_VALUE ? 2 : retainLastMsgs / 2);
            compacted = degradeAll(compacted, tightRetain);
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
        if (msgs == null || msgs.isEmpty()) {
            return msgs == null ? List.of() : msgs;
        }
        TokenBudget activeBudget = budget == null ? ModelProfile.defaults().budget() : budget;
        TokenMeter activeMeter = meter == null ? new TokenMeter(ModelProfile.defaults()) : meter;
        List<ToolDefinition> toolDefs = tools == null ? List.of() : tools;

        int tightRetain = Math.max(2, retainLastMsgs == Integer.MAX_VALUE ? 2 : retainLastMsgs / 2);
        List<Message> compacted = degradeAll(msgs, tightRetain);
        compacted = trimToTarget(compacted, activeBudget, activeMeter, toolDefs);
        log.warn("[Compactor] 超窗兜底压缩完成，估算 promptTokens={}",
                activeMeter.estimatePromptTokens(compacted, toolDefs));
        return compacted;
    }

    private List<Message> degradeAll(List<Message> msgs, int protectCount) {
        int msgCount = msgs.size();
        int protectStartIndex = Math.max(0, msgCount - protectCount);
        List<Message> compacted = new ArrayList<>(msgCount);
        for (int i = 0; i < msgCount; i++) {
            Message msg = msgs.get(i);
            if (msg.getRole() == Role.SYSTEM) {
                compacted.add(msg);
                continue;
            }
            compacted.add(degrade(msg, i >= protectStartIndex));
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

    private Message summarizeBeforeTrim(List<Message> doomed, CompactionContext ctx) {
        String body = tryLlmSummary(doomed, ctx.summaryProvider());
        if (body == null || body.isBlank()) {
            body = structuralSummary(doomed);
        }
        String markdown = body.trim();
        SessionSummaryStore.append(ctx.workDir(), ctx.sessionId(), markdown);
        return new Message(Role.SYSTEM, "[会话压缩摘要]\n" + markdown);
    }

    private static String tryLlmSummary(List<Message> doomed, LLMProvider provider) {
        if (provider == null || doomed == null || doomed.isEmpty()) {
            return null;
        }
        try {
            List<Message> req = List.of(
                    new Message(Role.SYSTEM, SUMMARY_SYSTEM_PROMPT),
                    new Message(Role.USER, formatForSummary(doomed)));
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
        StringBuilder sb = new StringBuilder();
        sb.append("## Completed\n");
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
        appendBullets(sb, conclusions.isEmpty() ? List.of("无") : conclusions.subList(0, Math.min(5, conclusions.size())));
        sb.append("\n## Open questions\n");
        appendBullets(sb, List.of("无（结构化压缩占位）"));
        sb.append("\n## Files touched\n");
        appendBullets(sb, files.isEmpty() ? List.of("无") : new ArrayList<>(files));
        return sb.toString();
    }

    private static void appendBullets(StringBuilder sb, List<String> items) {
        for (String item : items) {
            sb.append("- ").append(item).append('\n');
        }
    }

    private static String formatForSummary(List<Message> doomed) {
        StringBuilder sb = new StringBuilder();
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

    private static int removableCount(List<Message> msgs) {
        int count = 0;
        for (Message msg : msgs) {
            if (msg.getRole() != Role.SYSTEM) {
                count++;
            }
        }
        return Math.max(0, count - 1);
    }

    private static int firstRemovableIndex(List<Message> msgs) {
        for (int i = 0; i < msgs.size(); i++) {
            if (msgs.get(i).getRole() != Role.SYSTEM) {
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

    private static Message degrade(Message msg, boolean inWorkingMemory) {
        if (isToolResult(msg)) {
            String content = msg.getContent() == null ? "" : msg.getContent();
            if (!inWorkingMemory) {
                if (content.length() > FAR_MASK_THRESHOLD) {
                    int bytes = content.getBytes(StandardCharsets.UTF_8).length;
                    return copyWithContent(msg,
                            "…[为了节省内存，早期的工具输出已被系统强制清理。原始长度: "
                                    + bytes + " 字节]…");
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

    static boolean isToolResult(Message msg) {
        if (msg == null || msg.getRole() != Role.USER) {
            return false;
        }
        String id = msg.getToolCallId();
        return id != null && !id.isEmpty();
    }

    private static Message copyWithContent(Message original, String content) {
        return new Message(original.getRole(), content, original.getToolCalls(),
                original.getToolCallId(), original.getUsage());
    }
}
