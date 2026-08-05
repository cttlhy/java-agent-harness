package com.javaagentharness;

import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.eval.BenchmarkRunner;
import com.javaagentharness.eval.CaseLoader;
import com.javaagentharness.eval.TestCase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;

/**
 * 跑分入口，对应 Go 版 {@code cmd/bench/main.go}。
 * <p>
 * 启动示例：
 * {@code mvn spring-boot:run -Dspring-boot.run.main-class=com.javaagentharness.BenchmarkApplication}
 * <p>
 * 参数：
 * <ul>
 *   <li>{@code --cases <dir>} 用例目录，默认 {@code eval/cases}</li>
 *   <li>{@code --results <dir>} 结果目录，默认 {@code eval/results}</li>
 *   <li>{@code --baseline <file>} 基线文件，默认 {@code eval/baseline.json}</li>
 *   <li>{@code --compare-baseline} 与基线对比，回归则非零退出</li>
 *   <li>{@code --model <name>} 模型名，默认 glm-4.7</li>
 * </ul>
 */
public final class BenchmarkApplication {

    private static final Logger log = LoggerFactory.getLogger(BenchmarkApplication.class);

    private BenchmarkApplication() {
    }

    public static void main(String[] args) throws Exception {
        String apiKey = System.getenv("ZHIPU_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            log.error("请先导出 ZHIPU_API_KEY 环境变量进行跑分测试");
            System.exit(1);
        }

        BenchArgs cli = BenchArgs.parse(args);
        List<TestCase> testcases = CaseLoader.loadDirectory(cli.casesDir);
        if (testcases.isEmpty()) {
            log.error("用例目录为空: {}", cli.casesDir.toAbsolutePath());
            System.exit(1);
        }

        BenchmarkRunner runner = new BenchmarkRunner(
                cli.model,
                cli.resultsDir,
                cli.baselineFile,
                cli.compareBaseline,
                5.0,
                0.25,
                0.50);
        int code = runner.runSuite(BackgroundRequestContext.INSTANCE, testcases);
        System.exit(code);
    }

    private record BenchArgs(
            Path casesDir,
            Path resultsDir,
            Path baselineFile,
            boolean compareBaseline,
            String model
    ) {
        static BenchArgs parse(String[] args) {
            Path casesDir = Path.of("eval", "cases");
            Path resultsDir = Path.of("eval", "results");
            Path baselineFile = Path.of("eval", "baseline.json");
            boolean compareBaseline = false;
            String model = "glm-4.7";
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                switch (a) {
                    case "--cases" -> casesDir = Path.of(requireValue(args, ++i, a));
                    case "--results" -> resultsDir = Path.of(requireValue(args, ++i, a));
                    case "--baseline" -> baselineFile = Path.of(requireValue(args, ++i, a));
                    case "--compare-baseline" -> compareBaseline = true;
                    case "--model" -> model = requireValue(args, ++i, a);
                    default -> {
                        if (a.startsWith("-")) {
                            throw new IllegalArgumentException("未知参数: " + a);
                        }
                    }
                }
            }
            return new BenchArgs(casesDir, resultsDir, baselineFile, compareBaseline, model);
        }

        private static String requireValue(String[] args, int index, String flag) {
            if (index >= args.length) {
                throw new IllegalArgumentException(flag + " 需要参数值");
            }
            return args[index];
        }
    }
}
