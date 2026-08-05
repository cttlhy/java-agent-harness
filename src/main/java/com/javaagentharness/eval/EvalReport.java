package com.javaagentharness.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 评测结果落盘与基线对比。
 */
public final class EvalReport {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private EvalReport() {
    }

    public record SuiteSummary(
            String model,
            Instant timestamp,
            int total,
            int passed,
            double passRate,
            double totalCost,
            int totalTurns,
            int totalToolErrors,
            double avgTurns,
            double avgCost,
            List<TestResult> results
    ) {
    }

    public static SuiteSummary summarize(String model, List<TestResult> results) {
        Objects.requireNonNull(results, "results");
        int passed = 0;
        double cost = 0;
        int turns = 0;
        int errors = 0;
        for (TestResult r : results) {
            if (r.passed()) {
                passed++;
            }
            cost += r.totalCostUsd();
            turns += r.turnCount();
            errors += r.toolErrorCount();
        }
        int total = results.size();
        double rate = total == 0 ? 0.0 : (passed * 100.0) / total;
        double avgTurns = total == 0 ? 0.0 : (double) turns / total;
        double avgCost = total == 0 ? 0.0 : cost / total;
        return new SuiteSummary(
                model == null ? "" : model,
                Instant.now(),
                total,
                passed,
                rate,
                cost,
                turns,
                errors,
                avgTurns,
                avgCost,
                List.copyOf(results));
    }

    public static Path writeResult(Path resultsDir, SuiteSummary summary) throws IOException {
        Files.createDirectories(resultsDir);
        String name = "eval_" + summary.timestamp().toString().replace(':', '-');
        Path out = resultsDir.resolve(name + ".json");
        ObjectNode root = toJson(summary);
        MAPPER.writeValue(out.toFile(), root);
        return out;
    }

    public static ObjectNode toJson(SuiteSummary summary) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("model", summary.model());
        root.put("timestamp", summary.timestamp().toString());
        root.put("total", summary.total());
        root.put("passed", summary.passed());
        root.put("passRate", summary.passRate());
        root.put("totalCost", summary.totalCost());
        root.put("totalTurns", summary.totalTurns());
        root.put("totalToolErrors", summary.totalToolErrors());
        root.put("avgTurns", summary.avgTurns());
        root.put("avgCost", summary.avgCost());
        ArrayNode cases = root.putArray("cases");
        for (TestResult r : summary.results()) {
            ObjectNode c = cases.addObject();
            c.put("id", r.testCaseId());
            c.put("passed", r.passed());
            c.put("cost", r.totalCostUsd());
            c.put("durationMs", r.durationMs());
            c.put("turnCount", r.turnCount());
            c.put("toolErrorCount", r.toolErrorCount());
            c.put("errorMsg", r.errorMsg());
        }
        return root;
    }

    /**
     * 与基线对比：成功率下降，或平均 turn/cost 超过阈值上浮时失败。
     *
     * @param passRateDropTolerance 允许的成功率绝对下降（百分点），例如 5 表示可降 5%
     * @param avgTurnsInflation     平均 turn 允许上浮比例，例如 0.25 = +25%
     * @param avgCostInflation      平均 cost 允许上浮比例
     */
    public static CompareResult compareBaseline(
            SuiteSummary current,
            Path baselineFile,
            double passRateDropTolerance,
            double avgTurnsInflation,
            double avgCostInflation) throws IOException {
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(baselineFile, "baselineFile");
        if (!Files.isRegularFile(baselineFile)) {
            throw new IOException("基线文件不存在: " + baselineFile);
        }
        ObjectNode baseline = (ObjectNode) MAPPER.readTree(baselineFile.toFile());
        double basePassRate = baseline.path("passRate").asDouble();
        double baseAvgTurns = baseline.path("avgTurns").asDouble();
        double baseAvgCost = baseline.path("avgCost").asDouble();

        List<String> failures = new java.util.ArrayList<>();
        if (current.passRate() + passRateDropTolerance < basePassRate) {
            failures.add(String.format(
                    "passRate 回归: current=%.2f%% baseline=%.2f%% (tolerance=%.2f)",
                    current.passRate(), basePassRate, passRateDropTolerance));
        }
        if (baseAvgTurns > 0 && current.avgTurns() > baseAvgTurns * (1.0 + avgTurnsInflation)) {
            failures.add(String.format(
                    "avgTurns 超阈值: current=%.2f baseline=%.2f (inflation=%.0f%%)",
                    current.avgTurns(), baseAvgTurns, avgTurnsInflation * 100));
        }
        if (baseAvgCost > 0 && current.avgCost() > baseAvgCost * (1.0 + avgCostInflation)) {
            failures.add(String.format(
                    "avgCost 超阈值: current=%.6f baseline=%.6f (inflation=%.0f%%)",
                    current.avgCost(), baseAvgCost, avgCostInflation * 100));
        }
        return new CompareResult(failures.isEmpty(), List.copyOf(failures));
    }

    public record CompareResult(boolean ok, List<String> failures) {
    }
}
