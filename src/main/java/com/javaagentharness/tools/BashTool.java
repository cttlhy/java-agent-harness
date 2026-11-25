package com.javaagentharness.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.context.ToolErrorClassifier;
import com.javaagentharness.context.ToolException;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.schema.ToolResult;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

/**
 * 在当前工作区执行 bash 命令的工具。
 * <p>
 * 退出码语义见 {@link BashExitSemantics}：grep/diff/test 的 exit 1 视为成功并携带 exitCode。
 */
public class BashTool implements BaseTool {

    private static final long DEFAULT_TIMEOUT_SECONDS = 30;

    private final String workDir;
    private final long timeoutSeconds;

    public BashTool(String workDir) {
        this(workDir, DEFAULT_TIMEOUT_SECONDS);
    }

    BashTool(String workDir, long timeoutSeconds) {
        this.workDir = workDir;
        this.timeoutSeconds = timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SECONDS : timeoutSeconds;
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ToolDefinition DEFINITION;

    static {
        ObjectNode commandProperty = JsonNodeFactory.instance.objectNode();
        commandProperty.put("type", "string");
        commandProperty.put("description", "要执行的 bash 命令，例如: ls -la 或 go test ./...");
        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.set("command", commandProperty);
        ObjectNode inputSchema = JsonNodeFactory.instance.objectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        inputSchema.set("required", JsonNodeFactory.instance.arrayNode().add("command"));
        DEFINITION = new ToolDefinition(
                "bash",
                "在当前工作区执行任意的 bash 命令。支持链式命令(如 &&)。返回标准输出(stdout)和标准错误(stderr)。"
                        + "注意：grep/diff/test 等命令 exit 1 表示「无匹配/有差异/条件为假」，属正常结果而非失败。",
                inputSchema);
    }

    @Override
    public String name() {
        return DEFINITION.name();
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public String execute(RequestContext context, JsonNode args) throws Exception {
        ToolResult result = run(context, new ToolCall("local", name(), args));
        if (result.isError()) {
            throw new ToolException(
                    result.errorCode() == null ? ToolErrorCode.UNKNOWN : result.errorCode(),
                    result.output());
        }
        return result.output();
    }

    @Override
    public ToolResult run(RequestContext context, ToolCall call) throws Exception {
        JsonNode args = call.arguments();
        BashArgs input;
        try {
            input = MAPPER.treeToValue(args, BashArgs.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("参数解析失败: " + e.getMessage(), e);
        }
        if (input.command() == null || input.command().isBlank()) {
            throw new IllegalArgumentException("参数解析失败: 缺少 command");
        }
        String command = input.command();

        ProcessBuilder pb = new ProcessBuilder("bash", "-c", command);
        pb.directory(Paths.get(workDir).toFile());
        pb.redirectErrorStream(true);

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            return ToolResult.error(
                    call.id(),
                    String.format("执行报错: %s\n输出:\n", e.getMessage()),
                    ToolErrorCode.UNKNOWN);
        }

        StringBuilder outputBuffer = new StringBuilder();
        Thread readerThread = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                outputBuffer.append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // 进程已被终止时忽略读取异常
            }
        }, "bash-output-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        boolean timedOut = false;
        boolean cancelled = false;
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        try {
            while (true) {
                if (context.isCancelled()) {
                    process.destroyForcibly();
                    cancelled = true;
                    break;
                }
                if (process.waitFor(200, TimeUnit.MILLISECONDS)) {
                    break;
                }
                if (System.nanoTime() >= deadlineNanos) {
                    process.destroyForcibly();
                    timedOut = true;
                    break;
                }
            }
            readerThread.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            readerThread.join(1000);
            return ToolResult.unknown(
                    call.id(),
                    String.format("执行报错: %s\n输出:\n%s", e.getMessage(), outputBuffer),
                    ToolErrorCode.UNKNOWN);
        }

        String outputStr = outputBuffer.toString();

        if (cancelled) {
            String cancelledOut = outputStr
                    + (outputStr.isEmpty() ? "" : "\n")
                    + "[警告: 命令已因任务取消被强制终止。副作用可能已经发生，请先查证再决定是否继续。]";
            return ToolResult.unknown(call.id(), cancelledOut, ToolErrorCode.UNKNOWN);
        }

        if (timedOut) {
            String timeoutOut = outputStr
                    + (outputStr.isEmpty() ? "" : "\n")
                    + "[警告: 命令执行超时(" + timeoutSeconds
                    + "s)，已被系统强制终止。最终状态未知，副作用可能已经发生。禁止原样重试，请先只读查证。]";
            return ToolResult.unknown(call.id(), timeoutOut, ToolErrorCode.BASH_TIMEOUT);
        }

        int exitCode = process.exitValue();
        var clippedBlocks = ArtifactStore.spillToBlocks(workDir, context, call.id(), outputStr);
        String clipped = com.javaagentharness.schema.ContentBlocks.renderText(clippedBlocks);

        if (exitCode == 0) {
            if (clipped.isEmpty()) {
                return ToolResult.ok(call.id(), "命令执行成功，无终端输出。", 0);
            }
            return ToolResult.ok(call.id(), clippedBlocks, 0);
        }

        // grep/diff/test 等：exit 1 是协议上的正常否定结果
        if (BashExitSemantics.isBenignNonZero(command, exitCode)) {
            String note = BashExitSemantics.benignExitNote(command, exitCode);
            if (clipped.isEmpty()) {
                return ToolResult.ok(call.id(), note, exitCode);
            }
            java.util.List<com.javaagentharness.schema.ContentBlock> withNote =
                    new java.util.ArrayList<>();
            withNote.add(new com.javaagentharness.schema.ContentBlock.Text(note + "\n"));
            withNote.addAll(clippedBlocks);
            return ToolResult.ok(call.id(), withNote, exitCode);
        }

        String rawError = String.format(
                "执行报错: 进程退出码 %d\n输出:\n%s", exitCode, outputStr);
        throw new ToolException(ToolErrorClassifier.fromBashOutput(rawError), rawError);
    }

    private record BashArgs(String command) {
    }
}
