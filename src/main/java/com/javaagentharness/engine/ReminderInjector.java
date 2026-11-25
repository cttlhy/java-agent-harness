package com.javaagentharness.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolResult;
import com.javaagentharness.tools.BashExitSemantics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

/**
 * 负责在运行时监控上下文，并在模型陷入执念时动态注入打断信息或硬停。
 * <ul>
 *   <li>同指纹失败 ≥ {@link #NUDGE_THRESHOLD}：注入一次 {@link Role#USER} Reminder（不再重复灌）</li>
 *   <li>同指纹失败 ≥ {@link #HALT_THRESHOLD}：硬停，结束本轮 run</li>
 *   <li>工具成功：只清除该指纹（及 bash 粗指纹）的失败计数，不影响其它指纹</li>
 *   <li>bash：额外按命令动词做粗粒度失败累计，防止「换参数死磕」；
 *       探查型动词（grep/ls/kubectl 等）不走粗指纹，仅精确指纹累计</li>
 *   <li>待办指纹连续 {@link #STAGNATION_TURNS} 轮不变：复诵一次原始目标和当前待办，不硬停</li>
 * </ul>
 * <p>探索期成本由 {@link RunBudget}（费用 / token，回合可选）兜底，不再按「有无写入」判定空转。
 */
public final class ReminderInjector {

    private static final Logger log = LoggerFactory.getLogger(ReminderInjector.class);

    /** 触发软打断（只注入一次）的失败次数 */
    public static final int NUDGE_THRESHOLD = 3;

    /** 触发硬停的失败次数（Reminder 已被忽略后继续死磕） */
    public static final int HALT_THRESHOLD = 5;

    /**
     * 连续这么多轮工具调用后待办指纹仍不变，就复诵一次目标。
     * 几轮探索是正常的；再不变，说明注意力离开了当前待办。
     */
    public static final int STAGNATION_TURNS = 4;

    public enum Kind {
        NONE,
        NUDGE,
        HALT
    }

    /**
     * @param kind    决策类型
     * @param message NUDGE/HALT 时的上下文消息；NONE 时为 null
     */
    public record Decision(Kind kind, Message message) {
        public static Decision none() {
            return new Decision(Kind.NONE, null);
        }

        public static Decision nudge(Message message) {
            return new Decision(Kind.NUDGE, message);
        }

        public static Decision halt(Message message) {
            return new Decision(Kind.HALT, message);
        }

        public boolean isHalt() {
            return kind == Kind.HALT;
        }

        public boolean isNudge() {
            return kind == Kind.NUDGE;
        }
    }

    private final Map<String, Integer> consecutiveFailures = new HashMap<>();
    /** 已注入过 Reminder 的精确指纹，避免反复污染上下文 */
    private final Set<String> nudgedFingerprints = new HashSet<>();

    /** bash 命令动词级粗指纹失败计数 */
    private final Map<String, Integer> coarseFailures = new HashMap<>();
    private final Set<String> nudgedCoarseFingerprints = new HashSet<>();

    /** 上一轮看到的待办指纹；空表示当前没有待办。 */
    private String lastTodoDigest;
    /** 当前指纹已经连续出现的轮数。 */
    private int unchangedTodoTurns;
    /** 这一段停滞是否已经复诵过；待办一变就允许再次复诵。 */
    private boolean todoRecited;

    public ReminderInjector() {
    }

    /**
     * 生成工具调用的唯一指纹，用于判断大模型是否在重复相同的动作。
     */
    static String generateFingerprint(String toolName, JsonNode arguments) {
        try {
            MessageDigest hasher = MessageDigest.getInstance("MD5");
            hasher.update((toolName == null ? "" : toolName).getBytes(StandardCharsets.UTF_8));
            if (arguments != null) {
                hasher.update(arguments.toString().getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(hasher.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 not available", e);
        }
    }

    /**
     * bash 粗粒度指纹：{@code bash:<verb>}；非 bash、或探查型动词返回 null。
     * <p>
     * 例如 {@code cd .. && mvn compile | head} → {@code bash:mvn}；
     * {@code grep foo bar} → null（探查型，不累计粗指纹）。
     */
    static String generateCoarseFingerprint(String toolName, JsonNode arguments) {
        if (!"bash".equals(toolName)) {
            return null;
        }
        String verb = extractBashVerb(extractBashCommand(arguments));
        if (BashExitSemantics.isExploratoryVerb(verb)) {
            return null;
        }
        return "bash:" + verb;
    }

    static String extractBashCommand(JsonNode arguments) {
        if (arguments == null || !arguments.has("command")) {
            return "";
        }
        JsonNode cmd = arguments.get("command");
        return cmd == null || cmd.isNull() ? "" : cmd.asText("");
    }

    /**
     * 从链式 bash 中提取主命令动词（跳过 cd/export，取最后一个有意义段）。
     */
    static String extractBashVerb(String command) {
        return BashExitSemantics.extractVerb(command);
    }

    /**
     * 分析单次工具执行结果：精确指纹 +（bash）粗指纹失败累计。
     * <p>
     * 成功时只清除本工具对应指纹，不清空其它失败计数。
     * 仅 {@link ToolResult#isError()} 计入失败；grep exit 1 等语义成功不累计。
     */
    public Decision check(ToolCall lastToolCall, ToolResult lastResult) {
        String fingerprint = generateFingerprint(lastToolCall.name(), lastToolCall.arguments());
        String coarse = generateCoarseFingerprint(lastToolCall.name(), lastToolCall.arguments());

        if (!lastResult.isError()) {
            consecutiveFailures.remove(fingerprint);
            nudgedFingerprints.remove(fingerprint);
            if (coarse != null) {
                coarseFailures.remove(coarse);
                nudgedCoarseFingerprints.remove(coarse);
            }
            return Decision.none();
        }

        int failCount = consecutiveFailures.merge(fingerprint, 1, Integer::sum);
        log.info("[Reminder] 监控到工具 {} 执行失败，该参数特征连续失败次数: {}",
                lastToolCall.name(), failCount);

        int coarseCount = 0;
        if (coarse != null) {
            coarseCount = coarseFailures.merge(coarse, 1, Integer::sum);
            log.info("[Reminder] bash 粗指纹 {} 连续失败次数: {}", coarse, coarseCount);
        }

        int effective = Math.max(failCount, coarseCount);
        String label = failCount >= coarseCount
                ? lastToolCall.name()
                : (coarse != null ? coarse : lastToolCall.name());

        if (effective >= HALT_THRESHOLD) {
            log.warn("[Reminder] ⛔ 硬停：同参数/同类命令已失败 {} 次（阈值 {}），终止任务。",
                    effective, HALT_THRESHOLD);
            String haltMsg = String.format("""
                    [SYSTEM HALT]
                    任务已被引擎强制终止。工具 '%s' 使用相同或同类参数已连续失败 %d 次；
                    此前已注入过修正提醒，但无效重试仍在继续。
                    请直接向用户说明：当前无法用现有工具完成该目标，并列出需要的人工帮助。""",
                    label, effective);
            return Decision.halt(new Message(Role.USER, haltMsg));
        }

        boolean shouldNudge = false;
        if (failCount >= NUDGE_THRESHOLD && nudgedFingerprints.add(fingerprint)) {
            shouldNudge = true;
        }
        if (coarse != null
                && coarseCount >= NUDGE_THRESHOLD
                && nudgedCoarseFingerprints.add(coarse)) {
            shouldNudge = true;
        }

        if (shouldNudge) {
            log.warn("[Reminder] ⚠️ 触发死循环干预！注入强力修正指令（本指纹仅一次）。");
            String nudgeMsg = String.format("""
                    [SYSTEM REMINDER 警告]
                    你似乎陷入了死循环。你刚刚连续 %d 次使用相同或同类参数调用了 '%s' 工具，并且都失败了。
                    请立即停止这种无效的重试！你的注意力被当前的报错过度吸引了。
                    你需要：
                    1. 停止猜测参数。跳出当前的局部思维。
                    2. 彻底改变你的策略（换工具、换命令动词，而不是微调同一命令）。
                    3. 如果你确实无法通过系统工具解决当前问题，请直接结束任务并向用户说明你需要什么人工帮助，而不是继续盲目消耗 API 资源尝试。
                    注意：系统不会再次发送本提醒；若继续用相同或同类参数失败，任务将被强制终止。""",
                    effective, label);
            return Decision.nudge(new Message(Role.USER, nudgeMsg));
        }

        return Decision.none();
    }

    /**
     * Plan 模式下每个工具回合调用一次。
     * 待办指纹连续 {@link #STAGNATION_TURNS} 轮不变时，复诵一次目标和待办；同一段停滞只复诵一次。
     * 没有待办（指纹为空）时清零，不计数。
     *
     * @param todoDigest   {@link com.javaagentharness.tools.TodoStore#progressDigest} 的结果
     * @param goalExcerpt  原始目标摘录，可以是 null
     * @param todoSnapshot 当前待办快照正文，可以是 null
     */
    public Decision noteTodoProgress(String todoDigest, String goalExcerpt, String todoSnapshot) {
        if (todoDigest == null || todoDigest.isBlank()) {
            lastTodoDigest = null;
            unchangedTodoTurns = 0;
            todoRecited = false;
            return Decision.none();
        }
        if (todoDigest.equals(lastTodoDigest)) {
            unchangedTodoTurns++;
        } else {
            lastTodoDigest = todoDigest;
            unchangedTodoTurns = 1;
            todoRecited = false;
        }
        if (unchangedTodoTurns < STAGNATION_TURNS || todoRecited) {
            return Decision.none();
        }
        todoRecited = true;
        log.warn("[Reminder] 待办已连续 {} 轮没有变化，复诵原始目标。", unchangedTodoTurns);
        return Decision.nudge(new Message(Role.USER, recitation(goalExcerpt, todoSnapshot, unchangedTodoTurns)));
    }

    private static String recitation(String goal, String snapshot, int turns) {
        String safeGoal = goal == null || goal.isBlank() ? "（未能从会话中找回原始目标）" : goal.trim();
        String safeSnap = snapshot == null || snapshot.isBlank() ? "（当前没有待办快照）" : snapshot.trim();
        return """
                [PROGRESS RECITATION]
                已经连续 %d 轮调用了工具，但待办没有变化。先回到原目标，再决定下一步。
                原始目标: %s
                %s
                如果眼下的动作和待办无关，停下来，改做 in_progress 项或第一项 pending。
                不要为了局部细节继续深挖。本提醒在待办发生变化之前不会再发。
                """.formatted(turns, safeGoal, safeSnap);
    }
}
