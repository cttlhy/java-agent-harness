package com.javaagentharness.observability;

import com.javaagentharness.context.RequestContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Map;

/**
 * 把上下文窗口构成、压缩节省量和权限拦截记进已有 Trace。
 * <p>
 * 不另开界面：数字写在 Span 属性上，甘特图顶部和 JSON / OTLP 都能读到。
 */
public final class ContextObservation {

    private static final Logger log = LoggerFactory.getLogger(ContextObservation.class);

    private ContextObservation() {
    }

    /** 记在即将发出的 LLM Span 上：这次窗口里消息和工具定义各占多少。 */
    public static void recordWindow(Span span, int totalTokens, int messageTokens, int toolTokens) {
        if (span == null) {
            return;
        }
        double share = share(toolTokens, messageTokens + toolTokens);
        span.addAttribute("context_tokens_estimated", totalTokens);
        span.addAttribute("message_tokens", messageTokens);
        span.addAttribute("tool_definition_tokens", toolTokens);
        span.addAttribute("tool_definition_share", share);
        log.info("[Observe] 上下文估算 {} tk（消息 {}，工具定义 {}，占比 {}%）",
                totalTokens,
                messageTokens,
                toolTokens,
                String.format(Locale.ROOT, "%.1f", share * 100));
    }

    /**
     * 挂一个 {@code Context.Compact} 子 Span。没有已打开的 Trace 时只打日志，避免造出无人导出的根 Span。
     */
    public static void recordCompaction(
            RequestContext ctx,
            String trigger,
            int tokensBefore,
            int tokensAfter,
            int messagesBefore,
            int messagesAfter) {
        int saved = tokensBefore - tokensAfter;
        if (saved == 0 && messagesBefore == messagesAfter) {
            log.debug("[Observe] 压缩 {} 未改变窗口：{} tk，{} 条消息",
                    trigger, tokensBefore, messagesBefore);
            return;
        }
        log.info("[Observe] 压缩 {}：{} -> {} tk（节省 {}），消息 {} -> {}",
                trigger, tokensBefore, tokensAfter, saved, messagesBefore, messagesAfter);
        if (ctx == null || Trace.spanOf(ctx) == null) {
            return;
        }
        Trace.StartResult started = Trace.startSpan(ctx, "Context.Compact");
        Span span = started.span();
        span.addAttribute("trigger", trigger);
        span.addAttribute("tokens_before", tokensBefore);
        span.addAttribute("tokens_after", tokensAfter);
        span.addAttribute("tokens_saved", saved);
        span.addAttribute("messages_before", messagesBefore);
        span.addAttribute("messages_after", messagesAfter);
        span.endSpan();
    }

    /**
     * 汇总到根 Span，供甘特图顶栏和离线分析读取。
     * <p>
     * {@code last_tool_definition_share} 取最后一次「工具定义 Token &gt; 0」的模型调用，
     * 避免无工具的收尾回合把占比覆盖成 0。
     */
    public static void rollup(Span root, int toolCalls, int permissionDenials) {
        if (root == null) {
            return;
        }
        Totals totals = new Totals();
        walk(root, totals);

        root.addAttribute("compaction_count", totals.compactions);
        root.addAttribute("compaction_tokens_before", totals.tokensBefore);
        root.addAttribute("compaction_tokens_after", totals.tokensAfter);
        root.addAttribute("compaction_tokens_saved", totals.tokensSaved);
        root.addAttribute("tool_calls", toolCalls);
        root.addAttribute("permission_denials", permissionDenials);
        root.addAttribute("intercept_rate", share(permissionDenials, toolCalls));
        if (totals.seenToolShare) {
            root.addAttribute("last_tool_definition_share", totals.lastToolShare);
        }
        if (totals.seenCost) {
            root.addAttribute("estimated_cost_usd", totals.costUsd);
        }
    }

    private static void walk(Span span, Totals totals) {
        for (Span child : span.getChildren()) {
            consume(child, totals);
            walk(child, totals);
        }
    }

    private static void consume(Span span, Totals totals) {
        Map<String, Object> attrs = span.getAttributes();
        String name = span.getName();
        if ("Context.Compact".equals(name)) {
            totals.compactions++;
            totals.tokensBefore += intAttr(attrs, "tokens_before");
            totals.tokensAfter += intAttr(attrs, "tokens_after");
            totals.tokensSaved += intAttr(attrs, "tokens_saved");
        }
        if (name != null && name.startsWith("LLM.")) {
            int toolTokens = intAttr(attrs, "tool_definition_tokens");
            if (toolTokens > 0 && attrs.get("tool_definition_share") instanceof Number share) {
                totals.seenToolShare = true;
                totals.lastToolShare = share.doubleValue();
            }
        }
        if (attrs.get("estimated_cost") instanceof Number cost) {
            totals.seenCost = true;
            totals.costUsd += cost.doubleValue();
        }
    }

    private static int intAttr(Map<String, Object> attrs, String key) {
        Object value = attrs.get(key);
        return value instanceof Number n ? n.intValue() : 0;
    }

    static double share(int part, int total) {
        if (part <= 0 || total <= 0) {
            return 0;
        }
        return Math.round(part * 10_000.0 / total) / 10_000.0;
    }

    private static final class Totals {
        private int compactions;
        private int tokensBefore;
        private int tokensAfter;
        private int tokensSaved;
        private boolean seenToolShare;
        private double lastToolShare;
        private boolean seenCost;
        private double costUsd;
    }
}
