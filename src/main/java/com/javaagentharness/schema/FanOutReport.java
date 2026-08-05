package com.javaagentharness.schema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 并行 Fan-out 的聚合报告：多路 {@link SubagentReport} + 文件触及冲突提示 + 总用量。
 */
public record FanOutReport(List<NamedReport> reports, Usage totalUsage, Map<String, List<Integer>> fileConflicts) {

    public record NamedReport(int index, String taskPrompt, SubagentReport report) {
    }

    public FanOutReport {
        reports = reports == null ? List.of() : List.copyOf(reports);
        totalUsage = totalUsage == null ? Usage.EMPTY : totalUsage;
        fileConflicts = fileConflicts == null ? Map.of() : Map.copyOf(fileConflicts);
    }

    public static FanOutReport of(List<NamedReport> reports) {
        Usage total = Usage.EMPTY;
        Map<String, List<Integer>> fileToTasks = new LinkedHashMap<>();
        if (reports != null) {
            for (NamedReport nr : reports) {
                if (nr == null || nr.report() == null) {
                    continue;
                }
                total = total.plus(nr.report().usage());
                for (String file : nr.report().filesTouched()) {
                    fileToTasks.computeIfAbsent(file, k -> new ArrayList<>()).add(nr.index());
                }
            }
        }
        Map<String, List<Integer>> conflicts = new LinkedHashMap<>();
        for (Map.Entry<String, List<Integer>> e : fileToTasks.entrySet()) {
            if (e.getValue().size() > 1) {
                conflicts.put(e.getKey(), List.copyOf(e.getValue()));
            }
        }
        return new FanOutReport(reports, total, conflicts);
    }

    public int successCount() {
        int n = 0;
        for (NamedReport nr : reports) {
            if (nr.report() != null && nr.report().success()) {
                n++;
            }
        }
        return n;
    }

    public String formatForParent() {
        StringBuilder sb = new StringBuilder();
        sb.append("【并行探索报告】共 ").append(reports.size()).append(" 路，成功 ")
                .append(successCount()).append('/').append(reports.size()).append('\n');
        if (totalUsage.isPresent()) {
            sb.append(String.format(
                    "合计 Token: prompt=%d completion=%d total=%d%n",
                    totalUsage.promptTokens(),
                    totalUsage.completionTokens(),
                    totalUsage.totalTokens()));
        }
        if (!fileConflicts.isEmpty()) {
            sb.append("⚠ 文件触及重叠（只读并行通常无害，写操作前请注意）:\n");
            for (Map.Entry<String, List<Integer>> e : fileConflicts.entrySet()) {
                sb.append("  - ").append(e.getKey()).append(" ← 任务 ")
                        .append(e.getValue()).append('\n');
            }
        }
        for (NamedReport nr : reports) {
            sb.append("--- 任务 #").append(nr.index()).append(" ---\n");
            String prompt = nr.taskPrompt() == null ? "" : nr.taskPrompt().trim();
            if (prompt.length() > 80) {
                prompt = prompt.substring(0, 80) + "…";
            }
            sb.append("指令: ").append(prompt).append('\n');
            sb.append(nr.report() == null ? "(无报告)" : nr.report().formatForParent()).append('\n');
        }
        return sb.toString().trim();
    }
}
