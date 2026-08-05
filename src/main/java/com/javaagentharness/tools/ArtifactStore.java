package com.javaagentharness.tools;

import com.javaagentharness.context.RequestContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * 工具输出溢出到本地 artifact，使截断非破坏性。
 * <p>
 * 完整内容写入 {@code workDir/.harness/artifacts/<sessionId>/<toolCallId>.txt}；
 * 返回 head + 省略说明 + tail + 绝对路径，供模型用 bash grep/sed 二次检索。
 * <p>
 * {@code .harness/artifacts} 应按 session TTL 定期清理，见 {@link #cleanupOlderThan}。
 */
public final class ArtifactStore {

    /** 超过此字节数时溢出到 artifact。 */
    public static final int SPILL_THRESHOLD_BYTES = 8000;
    /** 返回预览的 head 字节数。 */
    public static final int HEAD_BYTES = 3_500;
    /** 返回预览的 tail 字节数。 */
    public static final int TAIL_BYTES = 3_500;

    private ArtifactStore() {
    }

    /**
     * 解析 artifact 文件路径（不创建目录）。
     */
    public static Path artifactPath(String workDir, String sessionId, String toolCallId) {
        Objects.requireNonNull(workDir, "workDir");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(toolCallId, "toolCallId");
        return Paths.get(workDir)
                .resolve(".harness")
                .resolve("artifacts")
                .resolve(safeSegment(sessionId))
                .resolve(safeSegment(toolCallId) + ".txt");
    }

    /**
     * 将完整内容写入 artifact，返回绝对路径。
     */
    public static Path write(String workDir, String sessionId, String toolCallId, String content)
            throws IOException {
        Path file = artifactPath(workDir, sessionId, toolCallId);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content == null ? "" : content, StandardCharsets.UTF_8);
        return file.toAbsolutePath().normalize();
    }

    /**
     * 内容未超限时返回单文本块；超限时返回 head/说明/tail 文本块 + FileRef。
     */
    public static List<com.javaagentharness.schema.ContentBlock> spillToBlocks(
            String workDir,
            RequestContext context,
            String toolCallId,
            String content) {
        if (content == null || content.isEmpty()) {
            return com.javaagentharness.schema.ContentBlocks.textOnly(content == null ? "" : content);
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= SPILL_THRESHOLD_BYTES) {
            return com.javaagentharness.schema.ContentBlocks.textOnly(content);
        }
        return spillBytesToBlocks(workDir, sessionIdOf(context), toolCallId, bytes, content);
    }

    /**
     * 字节数组版本。
     */
    public static List<com.javaagentharness.schema.ContentBlock> spillToBlocks(
            String workDir,
            RequestContext context,
            String toolCallId,
            byte[] content) {
        if (content == null || content.length == 0) {
            return List.of();
        }
        if (content.length <= SPILL_THRESHOLD_BYTES) {
            return com.javaagentharness.schema.ContentBlocks.textOnly(
                    new String(content, StandardCharsets.UTF_8));
        }
        String asString = new String(content, StandardCharsets.UTF_8);
        return spillBytesToBlocks(workDir, sessionIdOf(context), toolCallId, content, asString);
    }

    /**
     * 内容未超限时原样返回；超限时写入 artifact 并返回 head + 说明 + tail + 路径。
     */
    public static String spillIfNeeded(
            String workDir,
            RequestContext context,
            String toolCallId,
            String content) {
        return com.javaagentharness.schema.ContentBlocks.renderText(
                spillToBlocks(workDir, context, toolCallId, content));
    }

    /**
     * 字节数组版本，供 {@link ReadFileTool} 等直接读取文件时使用。
     */
    public static String spillIfNeeded(
            String workDir,
            RequestContext context,
            String toolCallId,
            byte[] content) {
        return com.javaagentharness.schema.ContentBlocks.renderText(
                spillToBlocks(workDir, context, toolCallId, content));
    }

    /**
     * 删除 {@code workDir/.harness/artifacts} 下修改时间早于 {@code maxAge} 的文件。
     * <p>
     * 建议与 {@link com.javaagentharness.engine.SessionManager} 的 session TTL 策略一并调度。
     *
     * @return 删除的文件数
     */
    public static int cleanupOlderThan(String workDir, Duration maxAge) throws IOException {
        Objects.requireNonNull(workDir, "workDir");
        Objects.requireNonNull(maxAge, "maxAge");
        Path root = Paths.get(workDir).resolve(".harness").resolve("artifacts");
        if (!Files.isDirectory(root)) {
            return 0;
        }
        Instant cutoff = Instant.now().minus(maxAge);
        int removed = 0;
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.filter(Files::isRegularFile).toList()) {
                if (Files.getLastModifiedTime(path).toInstant().isBefore(cutoff)) {
                    Files.delete(path);
                    removed++;
                }
            }
        }
        return removed;
    }

    static String sessionIdOf(RequestContext context) {
        if (context == null) {
            return "default";
        }
        return context.sessionId();
    }

    private static List<com.javaagentharness.schema.ContentBlock> spillBytesToBlocks(
            String workDir,
            String sessionId,
            String toolCallId,
            byte[] bytes,
            String fullText) {
        Path artifactFile;
        try {
            artifactFile = write(workDir, sessionId, toolCallId, fullText);
        } catch (IOException e) {
            String preview = headBytes(fullText, HEAD_BYTES)
                    + String.format(
                            "\n\n...[输出过长（共 %d 字节、%d 行），artifact 写入失败: %s]...\n\n",
                            bytes.length,
                            countLines(fullText),
                            e.getMessage())
                    + tailBytes(fullText, TAIL_BYTES);
            return List.of(new com.javaagentharness.schema.ContentBlock.Text(preview));
        }

        String head = headBytes(fullText, HEAD_BYTES);
        String tail = tailBytes(fullText, TAIL_BYTES);
        int lineCount = countLines(fullText);
        String note = String.format(
                "\n\n...[输出过长：共 %d 字节、%d 行，中间部分已省略。"
                        + "完整内容已写入 artifact，可用 bash grep/sed 对该路径二次检索]...\n\n",
                bytes.length,
                lineCount);
        return List.of(
                new com.javaagentharness.schema.ContentBlock.Text(head + note + tail),
                com.javaagentharness.schema.ContentBlock.FileRef.of(
                        artifactFile.toString(), bytes.length),
                com.javaagentharness.schema.ContentBlock.Meta.of(
                        "artifact", "use bash grep/sed on the file_ref path"));
    }

    private static String spillBytes(
            String workDir,
            String sessionId,
            String toolCallId,
            byte[] bytes,
            String fullText) {
        return com.javaagentharness.schema.ContentBlocks.renderText(
                spillBytesToBlocks(workDir, sessionId, toolCallId, bytes, fullText));
    }

    static String headBytes(String text, int maxBytes) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        int cut = safeUtf8Cut(bytes, maxBytes);
        return new String(bytes, 0, cut, StandardCharsets.UTF_8);
    }

    static String tailBytes(String text, int maxBytes) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        int start = safeUtf8Start(bytes, bytes.length - maxBytes);
        return new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
    }

    private static int safeUtf8Cut(byte[] bytes, int maxBytes) {
        int cut = Math.min(maxBytes, bytes.length);
        while (cut > 0 && (bytes[cut] & 0xC0) == 0x80) {
            cut--;
        }
        return cut;
    }

    private static int safeUtf8Start(byte[] bytes, int rawStart) {
        int start = Math.max(0, Math.min(rawStart, bytes.length));
        while (start < bytes.length && (bytes[start] & 0xC0) == 0x80) {
            start++;
        }
        return start;
    }

    static int countLines(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int lines = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                lines++;
            }
        }
        return lines;
    }

    static String safeSegment(String raw) {
        String safe = raw.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
        if (safe.isBlank()) {
            safe = "unknown";
        }
        if (safe.length() > 180) {
            safe = safe.substring(0, 140) + "_" + Integer.toHexString(raw.hashCode());
        }
        return safe;
    }
}
