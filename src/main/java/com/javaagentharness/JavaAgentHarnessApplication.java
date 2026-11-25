package com.javaagentharness;

import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.engine.ConsoleReporter;
import com.javaagentharness.engine.Loop;
import com.javaagentharness.engine.Reporter;
import com.javaagentharness.engine.RunResult;
import com.javaagentharness.engine.Session;
import com.javaagentharness.engine.SessionManager;
import com.javaagentharness.observability.Span;
import com.javaagentharness.observability.Trace;
import com.javaagentharness.memory.SessionStore;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.safety.PermissionMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * CLI 入口：薄适配器，只解析参数并提供 Reporter / Approver；其余由 {@link Harness#boot} 装配。
 */
public class JavaAgentHarnessApplication {

    private static final Logger log = LoggerFactory.getLogger(JavaAgentHarnessApplication.class);

    private static final String USAGE =
            "用法: java-agent-harness -prompt \"你的任务描述\" [-dir /path/to/workdir]"
                    + " [-session session_id | -continue]"
                    + " [-plan] [-permission-mode auto|ask|deny] [-model name] [-fallback-model name]";

    public static void main(String[] args) {
        CliArgs cli = CliArgs.parse(args);
        if (cli.prompt == null || cli.prompt.isBlank()) {
            System.out.println(USAGE);
            System.exit(1);
        }

        String workDir = Path.of(cli.dir).toAbsolutePath().normalize().toString();
        String sessionId;
        try {
            sessionId = resolveCliSession(workDir, cli.session, cli.continueLatest);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(1);
            return;
        }

        System.out.println("==================================================");
        System.out.println("🚀 启动 java-agent-harness CLI 引擎...");
        System.out.printf("📁 锁定工作区: %s%n", workDir);
        System.out.printf("💬 会话: %s%n", sessionId);
        System.out.printf("📋 Plan Mode: %s%n", cli.planMode ? "ON" : "OFF");
        System.out.printf("🔐 Permission Mode: %s%n", cli.permissionMode);
        System.out.printf("🧠 Model: %s%n", cli.model);
        System.out.println("==================================================");

        Harness.BootResult boot = Harness.boot(Harness.BootOptions.defaults()
                .withModel(cli.model)
                .withFallbackModel(cli.fallbackModel)
                .withPlanMode(cli.planMode)
                .withPermissionMode(cli.permissionMode)
                .withApprover(Harness.defaultApprover(cli.permissionMode)));

        Session sess = SessionManager.GLOBAL.getOrCreate(sessionId, workDir);
        Loop eng = boot.factory().create(workDir, sess);

        Trace.StartResult started = Trace.startSpan(BackgroundRequestContext.INSTANCE, "CLI.TaskRun");
        RequestContext ctx = started.context();
        Span rootSpan = started.span();
        rootSpan.addAttribute("Prompt", cli.prompt);
        rootSpan.addAttribute("PlanMode", String.valueOf(cli.planMode));
        rootSpan.addAttribute("Model", boot.modelName());

        int exitCode = 0;
        RunResult runResult = RunResult.completed(0);
        try {
            Reporter reporter = new ConsoleReporter();
            System.out.printf("%n🎯 收到任务: %s%n%n", cli.prompt);

            Message last = sess.peekLast();
            if (last == null
                    || last.getRole() != Role.USER
                    || !cli.prompt.equals(last.getContent())) {
                sess.append(new Message(Role.USER, cli.prompt));
            } else {
                log.info("[CLI] 跳过重复 USER prompt（与会话末条相同）");
            }

            runResult = eng.run(ctx, sess, reporter);
        } catch (RuntimeException e) {
            rootSpan.recordError(e);
            log.error("\n💥 引擎运行崩溃: {}", e.getMessage(), e);
            exitCode = 1;
        } finally {
            rootSpan.endSpan();
            try {
                var exported = Trace.exportTrace(rootSpan, workDir, sess.getId());
                log.info("📊 [Tracing] JSON: {}", exported.jsonFile());
                log.info("📊 [Tracing] 打开甘特图回放: {}", exported.htmlFile().toAbsolutePath());
            } catch (Exception exportErr) {
                log.warn("导出 Trace 失败: {}", exportErr.getMessage());
            }
        }

        if (exitCode != 0) {
            System.exit(exitCode);
        }

        Duration elapsed = Duration.ofMillis(rootSpan.getDurationMs());
        System.out.println("\n==================================================");
        System.out.printf("%s 总耗时: %s%n", finishBanner(runResult.outcome()), formatDuration(elapsed));
        System.out.printf("💰 Session 累计消耗: $%.6f | Token: Input %d, Output %d%n",
                sess.getTotalCostUsd(), sess.getTotalPromptTokens(), sess.getTotalCompletionTokens());
        System.out.println("==================================================");
    }

    private static String finishBanner(RunResult.Outcome outcome) {
        return switch (outcome) {
            case COMPLETED -> "✨ 任务圆满结束。";
            case CANCELLED -> "⛔ 任务已取消。";
            case HALTED -> "⛔ 任务被引擎强制终止。";
            case BUDGET -> "⛔ 任务因预算熔断终止。";
        };
    }

    private static String formatDuration(Duration d) {
        long millis = d.toMillis();
        if (millis < 1000) {
            return millis + "ms";
        }
        long seconds = millis / 1000;
        long remMs = millis % 1000;
        if (seconds < 60) {
            return String.format("%d.%03ds", seconds, remMs);
        }
        long minutes = seconds / 60;
        long remSec = seconds % 60;
        return String.format("%dm%ds", minutes, remSec);
    }

    /**
     * CLI 会话策略：默认每次启动新开会话；{@code -continue} 续接本工作区最近一次 CLI 会话；
     * {@code -session} 指定 id。二者不能同时使用。
     */
    static String resolveCliSession(String workDir, String explicitSession, boolean continueLatest) {
        if (continueLatest && explicitSession != null) {
            throw new IllegalArgumentException("-session 与 -continue 不能同时使用");
        }
        if (explicitSession != null && !explicitSession.isBlank()) {
            return explicitSession;
        }
        if (continueLatest) {
            String latest = SessionStore.latestCliSessionId(workDir);
            if (latest == null) {
                throw new IllegalArgumentException("没有可恢复的 CLI 会话");
            }
            return latest;
        }
        String base = "cli-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now());
        if (!Files.isRegularFile(SessionStore.sessionFile(workDir, base))) {
            return base;
        }
        return base + "-" + Long.toHexString(System.nanoTime());
    }

    private static final class CliArgs {
        final String prompt;
        final String dir;
        final String session;
        final boolean continueLatest;
        final boolean planMode;
        final PermissionMode permissionMode;
        final String model;
        final String fallbackModel;

        private CliArgs(
                String prompt,
                String dir,
                String session,
                boolean continueLatest,
                boolean planMode,
                PermissionMode permissionMode,
                String model,
                String fallbackModel) {
            this.prompt = prompt;
            this.dir = dir;
            this.session = session;
            this.continueLatest = continueLatest;
            this.planMode = planMode;
            this.permissionMode = permissionMode;
            this.model = model;
            this.fallbackModel = fallbackModel;
        }

        static CliArgs parse(String[] args) {
            String prompt = null;
            String dir = ".";
            String session = null;
            boolean continueLatest = false;
            boolean planMode = false;
            PermissionMode permissionMode = PermissionMode.AUTO;
            String model = Harness.DEFAULT_MODEL;
            String fallbackModel = null;

            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                String[] kv = splitFlag(arg);
                String flag = kv[0];
                String inline = kv[1];

                switch (flag) {
                    case "-prompt", "--prompt" ->
                            prompt = inline != null ? inline : requireValue(args, ++i, flag);
                    case "-dir", "--dir" ->
                            dir = inline != null ? inline : requireValue(args, ++i, flag);
                    case "-session", "--session" ->
                            session = inline != null ? inline : requireValue(args, ++i, flag);
                    case "-continue", "--continue" -> continueLatest = true;
                    case "-plan", "--plan", "-plan-mode", "--plan-mode" -> {
                        planMode = parseBoolFlag(args, i, flag, inline);
                        if (inline == null && i + 1 < args.length && isBoolToken(args[i + 1])) {
                            i++;
                        }
                    }
                    case "-permission-mode", "--permission-mode" -> {
                        String raw = inline != null ? inline : requireValue(args, ++i, flag);
                        permissionMode = PermissionMode.parse(raw);
                    }
                    case "-model", "--model" ->
                            model = inline != null ? inline : requireValue(args, ++i, flag);
                    case "-fallback-model", "--fallback-model" ->
                            fallbackModel = inline != null ? inline : requireValue(args, ++i, flag);
                    case "-no-fallback", "--no-fallback" -> fallbackModel = "";
                    case "-h", "--help" -> {
                        System.out.println(USAGE);
                        System.exit(0);
                    }
                    default -> {
                        System.err.println("未知参数: " + arg);
                        System.out.println(USAGE);
                        System.exit(1);
                    }
                }
            }
            return new CliArgs(prompt, dir, session, continueLatest, planMode, permissionMode, model, fallbackModel);
        }

        private static String[] splitFlag(String arg) {
            int eq = arg.indexOf('=');
            if (eq <= 0) {
                return new String[]{arg, null};
            }
            return new String[]{arg.substring(0, eq), arg.substring(eq + 1)};
        }

        private static String requireValue(String[] args, int index, String flag) {
            if (index >= args.length) {
                System.err.println("参数 " + flag + " 需要一个值");
                System.exit(1);
            }
            return args[index];
        }

        private static boolean parseBoolFlag(String[] args, int index, String flag, String inline) {
            if (inline != null) {
                return parseBoolValue(inline, flag);
            }
            if (index + 1 < args.length && isBoolToken(args[index + 1])) {
                return parseBoolValue(args[index + 1], flag);
            }
            return true;
        }

        private static boolean isBoolToken(String token) {
            return "true".equalsIgnoreCase(token)
                    || "false".equalsIgnoreCase(token)
                    || "1".equals(token)
                    || "0".equals(token);
        }

        private static boolean parseBoolValue(String raw, String flag) {
            if ("true".equalsIgnoreCase(raw) || "1".equals(raw)) {
                return true;
            }
            if ("false".equalsIgnoreCase(raw) || "0".equals(raw)) {
                return false;
            }
            System.err.println("参数 " + flag + " 期望 true/false，收到: " + raw);
            System.exit(1);
            return false;
        }
    }
}
