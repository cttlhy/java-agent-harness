package com.javaagentharness.memory;

import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 按 token 预算从 Session 历史中选取窗口（条数/预算裁切）。
 * <p>内容级降级（掩码 / 掐头去尾 / 折叠 Thinking）由 {@link Compactor} 在超水位线时负责。
 * <ul>
 *   <li>从尾部向前填充，直到触及预算或条数上限</li>
 *   <li>若最早的真实用户请求已被挤出窗口，则钉在最前</li>
 *   <li>裁掉切片首部的孤儿 ToolResult，避免 LLM API 400</li>
 * </ul>
 * Token 估算统一走注入的 {@link TokenMeter}。
 */
public final class WorkingMemory {

    /** 默认工作记忆 token 预算（不含 system prompt）。 */
    public static final int DEFAULT_TOKEN_BUDGET = 8_000;
    /** 默认最多纳入的消息条数。 */
    public static final int DEFAULT_MAX_MESSAGES = 40;
    private static final int ANCHOR_CONTENT_LIMIT = 500;

    private WorkingMemory() {
    }

    public static List<Message> select(List<Message> history, TokenMeter meter) {
        return select(history, DEFAULT_TOKEN_BUDGET, DEFAULT_MAX_MESSAGES, meter);
    }

    public static List<Message> select(List<Message> history, int tokenBudget, int maxMessages, TokenMeter meter) {
        Objects.requireNonNull(meter, "meter");
        if (history == null || history.isEmpty()) {
            return new ArrayList<>();
        }
        int budget = Math.max(0, tokenBudget);
        int maxMsg = maxMessages <= 0 ? Integer.MAX_VALUE : maxMessages;

        List<Message> recent = new ArrayList<>();
        int used = 0;
        for (int i = history.size() - 1; i >= 0 && recent.size() < maxMsg; i--) {
            Message msg = history.get(i);
            int cost = meter.estimateMessage(msg);
            if (!recent.isEmpty() && used + cost > budget) {
                break;
            }
            recent.add(0, msg);
            used += cost;
        }

        dropOrphanToolResults(recent);
        used = sumTokens(recent, meter);

        Message anchor = findAnchor(history);
        if (anchor != null && !containsSame(recent, anchor)) {
            Message pinned = pinAnchor(anchor);
            int pinCost = meter.estimateMessage(pinned);
            while (!recent.isEmpty() && used + pinCost > budget && recent.size() > 1) {
                Message removed = recent.remove(0);
                used -= meter.estimateMessage(removed);
                dropOrphanToolResults(recent);
                used = sumTokens(recent, meter);
            }
            if (used + pinCost <= budget || recent.isEmpty()) {
                recent.add(0, pinned);
            }
        }
        return recent;
    }

    static boolean isToolResult(Message msg) {
        if (msg == null || msg.getRole() != Role.USER) {
            return false;
        }
        String toolCallId = msg.getToolCallId();
        return toolCallId != null && !toolCallId.isEmpty();
    }

    static void dropOrphanToolResults(List<Message> messages) {
        while (!messages.isEmpty()) {
            if (isToolResult(messages.get(0))) {
                messages.remove(0);
            } else {
                break;
            }
        }
    }

    /**
     * 从历史里抽出用户最初的目标，跳过工具结果和 harness 注入的提醒。
     * 找不到时返回 null。{@code maxChars <= 0} 表示不截断。
     */
    public static String goalExcerpt(List<Message> history, int maxChars) {
        Message anchor = findAnchor(history);
        if (anchor == null) {
            return null;
        }
        String text = goalText(anchor.getContent());
        if (text == null || text.isBlank()) {
            return null;
        }
        if (maxChars > 0 && text.length() > maxChars) {
            return text.substring(0, maxChars) + "…";
        }
        return text;
    }

    static Message findAnchor(List<Message> history) {
        if (history == null) {
            return null;
        }
        for (Message msg : history) {
            if (msg == null || msg.getRole() != Role.USER || isToolResult(msg)) {
                continue;
            }
            String text = goalText(msg.getContent());
            if (text != null && !text.isBlank()) {
                return msg;
            }
        }
        return null;
    }

    /**
     * 把一条用户消息还原成目标正文。
     * harness 自己注入的快照、提醒、摘要返回 null，不应当成用户目标。
     */
    static String goalText(String content) {
        if (content == null) {
            return null;
        }
        String trimmed = content.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.startsWith("[TODO SNAPSHOT]")
                || trimmed.startsWith("[SYSTEM REMINDER")
                || trimmed.startsWith("[SYSTEM HALT]")
                || trimmed.startsWith("[COMPLETION GATE]")
                || trimmed.startsWith("[PROGRESS RECITATION]")
                || trimmed.startsWith("[会话压缩摘要]")) {
            return null;
        }
        String marker = "用户最初的请求:";
        if (trimmed.startsWith("[会话早期上下文]")) {
            int at = trimmed.indexOf(marker);
            if (at < 0) {
                return null;
            }
            String rest = trimmed.substring(at + marker.length()).trim();
            return rest.isEmpty() ? null : rest;
        }
        return trimmed;
    }

    private static Message pinAnchor(Message anchor) {
        String content = anchor.getContent();
        if (content.length() > ANCHOR_CONTENT_LIMIT) {
            content = content.substring(0, ANCHOR_CONTENT_LIMIT) + "…";
        }
        return new Message(Role.USER, "[会话早期上下文]\n用户最初的请求: " + content);
    }

    private static int sumTokens(List<Message> messages, TokenMeter meter) {
        int sum = 0;
        for (Message msg : messages) {
            sum += meter.estimateMessage(msg);
        }
        return sum;
    }

    private static boolean containsSame(List<Message> window, Message target) {
        for (Message msg : window) {
            if (msg == target) {
                return true;
            }
            if (msg.getRole() == target.getRole()
                    && equalsNullable(msg.getContent(), target.getContent())
                    && equalsNullable(msg.getToolCallId(), target.getToolCallId())) {
                return true;
            }
        }
        return false;
    }

    private static boolean equalsNullable(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
