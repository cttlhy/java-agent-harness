package com.javaagentharness.eval;

import com.javaagentharness.Harness;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.engine.Loop;
import com.javaagentharness.engine.Reporter;
import com.javaagentharness.engine.RunBudget;
import com.javaagentharness.engine.Session;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 自动化 Harness Benchmark 跑分器。
 * <p>
 * 通过 {@link Harness#boot} 复用生产装配路径。
 */
public final class BenchmarkRunner {

    private static final Logger log = LoggerFactory.getLogger(BenchmarkRunner.class);
    private static final long SCRIPT_TIMEOUT_SECONDS = 60;

    private final String modelName;
    private final Path resultsDir;
    private final Path baselineFile;
    private final boolean compareBaseline;
    private final double passRateDropTolerance;
    private final double avgTurnsInflation;
    private final double avgCostInflation;

    public BenchmarkRunner(String modelName) {
        this(modelName, Path.of("eval", "results"), Path.of("eval", "baseline.json"), false,
                5.0, 0.25, 0.50);
    }

    public BenchmarkRunner(
            String modelName,
            Path resultsDir,
            Path baselineFile,
            boolean compareBaseline,
            double passRateDropTolerance,
            double avgTurnsInflation,
            double avgCostInflation) {
        this.modelName = Objects.requireNonNull(modelName, "modelName");
        this.resultsDir = Objects.requireNonNull(resultsDir, "resultsDir");
        this.baselineFile = baselineFile;
        this.compareBaseline = compareBaseline;
        this.passRateDropTolerance = passRateDropTolerance;
        this.avgTurnsInflation = avgTurnsInflation;
        this.avgCostInflation = avgCostInflation;
    }

    public static BenchmarkRunner newBenchmarkRunner(String model) {
        return new BenchmarkRunner(model);
    }

    public int runSuite(RequestContext context, List<TestCase> testcases) {
        Objects.requireNonNull(testcases, "testcases");
        RequestContext ctx = context == null ? BackgroundRequestContext.INSTANCE : context;

        log.info("==================================================");
        log.info("🚀 启动自动化 Harness Benchmark 评估... | 模型: {}", modelName);
        log.info("==================================================");

        List<TestResult> results = new ArrayList<>(testcases.size());
        int passedCount = 0;
        double totalCost = 0.0;
        int totalTurns = 0;
        int totalToolErrors = 0;

        for (TestCase tc : testcases) {
            log.info("\n>>> ⏳ 正在执行用例 [{}]: {}", tc.id(), tc.name());

            TestResult res = runSingleTest(ctx, tc);
            results.add(res);

            totalTurns += res.turnCount();
            totalToolErrors += res.toolErrorCount();
            if (res.passed()) {
                passedCount++;
                log.info(">>> ✅ 用例 [{}] 测试通过! | 耗时: {}ms | 花费: ${} | turns={} | toolErrors={}",
                        tc.id(), res.durationMs(), String.format("%.6f", res.totalCostUsd()),
                        res.turnCount(), res.toolErrorCount());
            } else {
                log.info(">>> ❌ 用例 [{}] 测试失败! | 错误: {} | turns={} | toolErrors={}",
                        tc.id(), res.errorMsg(), res.turnCount(), res.toolErrorCount());
            }
            totalCost += res.totalCostUsd();
        }

        int total = testcases.size();
        double rate = total == 0 ? 0.0 : (passedCount * 100.0) / total;
        log.info("\n================ 🏆 跑分终极报告 ================");
        log.info("总用例数: {} | 成功数: {} | 成功率: {}%",
                total, passedCount, String.format("%.2f", rate));
        log.info("总消耗成本: ${}", String.format("%.6f", totalCost));
        log.info("总 Turn 数: {} | 总工具错误数: {}", totalTurns, totalToolErrors);
        log.info("==================================================");

        EvalReport.SuiteSummary summary = EvalReport.summarize(modelName, results);
        try {
            Path out = EvalReport.writeResult(resultsDir, summary);
            log.info("[Eval] 结果已写入: {}", out.toAbsolutePath());
        } catch (IOException e) {
            log.warn("[Eval] 写入结果失败: {}", e.getMessage());
        }

        if (!compareBaseline) {
            return 0;
        }
        if (baselineFile == null) {
            log.error("[Eval] --compare-baseline 已开启但未指定基线文件");
            return 2;
        }
        try {
            EvalReport.CompareResult cmp = EvalReport.compareBaseline(
                    summary, baselineFile,
                    passRateDropTolerance, avgTurnsInflation, avgCostInflation);
            if (cmp.ok()) {
                log.info("[Eval] 基线对比通过: {}", baselineFile);
                return 0;
            }
            for (String failure : cmp.failures()) {
                log.error("[Eval] 基线回归: {}", failure);
            }
            return 1;
        } catch (IOException e) {
            log.error("[Eval] 基线对比失败: {}", e.getMessage());
            return 2;
        }
    }

    private TestResult runSingleTest(RequestContext context, TestCase tc) {
        long startNanos = System.nanoTime();

        Path workDir = Path.of(System.getProperty("user.dir"), "workspace",
                tc.id() + "_" + (System.currentTimeMillis() / 1000L));
        try {
            Files.createDirectories(workDir);
        } catch (IOException e) {
            return TestResult.fail(tc.id(), 0, elapsedMs(startNanos),
                    "创建沙箱目录失败: " + e.getMessage(), 0, 0);
        }
        String workDirStr = workDir.toAbsolutePath().normalize().toString();

        if (tc.setupScript() != null && !tc.setupScript().isBlank()) {
            ScriptOutcome setup = runBash(workDirStr, tc.setupScript());
            if (!setup.ok()) {
                return TestResult.fail(tc.id(), 0, elapsedMs(startNanos),
                        "靶机 Setup 失败: " + setup.output(), 0, 0);
            }
        }

        Session session = new Session(tc.id(), workDirStr, List.of(), false);
        int maxTurns = tc.maxTurns() > 0 ? tc.maxTurns() : Loop.DEFAULT_MAX_TURNS;
        Harness.BootResult boot = Harness.boot(
                Harness.evalOptions(modelName).withFallbackModel(""));
        Loop eng = boot.factory().create(workDirStr, session, RunBudget.ofMaxTurns(maxTurns));

        MetricsReporter metrics = new MetricsReporter();
        session.append(new Message(Role.USER, tc.taskPrompt()));
        int turnCount = 0;
        try {
            turnCount = eng.run(context, session, metrics).turnCount();
        } catch (RuntimeException e) {
            return TestResult.fail(
                    tc.id(),
                    session.getTotalCostUsd(),
                    elapsedMs(startNanos),
                    "Agent 崩溃: " + e.getMessage(),
                    eng.lastTurnCount(),
                    metrics.toolErrorCount());
        }

        ScriptOutcome validate = runBash(workDirStr, tc.validateScript());
        long duration = elapsedMs(startNanos);
        if (!validate.ok()) {
            return TestResult.fail(
                    tc.id(),
                    session.getTotalCostUsd(),
                    duration,
                    "验证脚本执行失败: " + validate.output(),
                    turnCount,
                    metrics.toolErrorCount());
        }

        return TestResult.pass(
                tc.id(),
                session.getTotalCostUsd(),
                duration,
                turnCount,
                metrics.toolErrorCount());
    }

    private static ScriptOutcome runBash(String workDir, String script) {
        if (script == null || script.isBlank()) {
            return ScriptOutcome.ok("");
        }
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", script);
        pb.directory(Path.of(workDir).toFile());
        pb.redirectErrorStream(true);
        try {
            Process process = pb.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean finished = process.waitFor(SCRIPT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return ScriptOutcome.fail(output + "\n(脚本执行超时)");
            }
            int code = process.exitValue();
            return code == 0 ? ScriptOutcome.ok(output) : ScriptOutcome.fail(output);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return ScriptOutcome.fail(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private record ScriptOutcome(boolean ok, String output) {
        static ScriptOutcome ok(String output) {
            return new ScriptOutcome(true, output == null ? "" : output);
        }

        static ScriptOutcome fail(String output) {
            return new ScriptOutcome(false, output == null ? "" : output);
        }
    }

    private static final class MetricsReporter implements Reporter {
        private final AtomicInteger toolErrors = new AtomicInteger();

        int toolErrorCount() {
            return toolErrors.get();
        }

        @Override
        public void onThinking(RequestContext context) {
        }

        @Override
        public void onToolCall(RequestContext context, String toolName, String args) {
        }

        @Override
        public void onToolResult(RequestContext context, String toolName, String result, boolean isError) {
            if (isError) {
                toolErrors.incrementAndGet();
            }
        }

        @Override
        public void onMessage(RequestContext context, String content) {
        }
    }
}
