package com.javaagentharness.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 会话压缩摘要落盘：{@code workDir/.harness/state/<sessionId>/summary.md}。
 */
public final class SessionSummaryStore {

    private static final Logger log = LoggerFactory.getLogger(SessionSummaryStore.class);
    /** 每次 append 的块以 ISO 时间戳标题开头，避免和摘要正文里的 {@code ## Completed} 混淆。 */
    private static final Pattern BLOCK_START = Pattern.compile("(?m)^## \\d{4}-\\d{2}-\\d{2}T");

    private SessionSummaryStore() {
    }

    public static Path summaryFile(String workDir, String sessionId) {
        Objects.requireNonNull(workDir, "workDir");
        Objects.requireNonNull(sessionId, "sessionId");
        return Paths.get(workDir)
                .resolve(".harness")
                .resolve("state")
                .resolve(safeSessionDir(sessionId))
                .resolve("summary.md");
    }

    /** 注入上下文时最多带上的字符数，避免摘要本身撑满窗口。 */
    public static final int RECALL_CHAR_LIMIT = 2_000;

    /** 追加一段带时间戳的摘要块；失败只记日志。 */
    public static void append(String workDir, String sessionId, String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return;
        }
        Path file = summaryFile(workDir, sessionId);
        String block = "## " + Instant.now() + "\n\n" + markdown.trim() + "\n\n";
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(
                    file,
                    block,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("[SessionSummaryStore] 写入摘要失败 workDir={}, session={}: {}",
                    workDir, sessionId, e.getMessage());
        }
    }

    /**
     * 最近一次摘要块。文件不存在或读失败时返回 null。
     * 供窗口装不下早期历史时重新注入。
     */
    public static String latest(String workDir, String sessionId) {
        Path file = summaryFile(workDir, sessionId);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            return lastBlock(text);
        } catch (IOException e) {
            log.warn("[SessionSummaryStore] 读取摘要失败 workDir={}, session={}: {}",
                    workDir, sessionId, e.getMessage());
            return null;
        }
    }

    static String lastBlock(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher matcher = BLOCK_START.matcher(text);
        int start = -1;
        while (matcher.find()) {
            start = matcher.start();
        }
        String block = (start < 0 ? text : text.substring(start)).trim();
        if (block.isEmpty()) {
            return null;
        }
        if (block.length() > RECALL_CHAR_LIMIT) {
            block = block.substring(block.length() - RECALL_CHAR_LIMIT);
        }
        return block;
    }

    /** 与待办目录使用同一套会话目录名，避免 Windows 上因 {@code :} 等字符写入失败。 */
    static String safeSessionDir(String sessionId) {
        String raw = sessionId == null || sessionId.isBlank() ? "default" : sessionId;
        String cleaned = raw.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
        return cleaned.isBlank() ? "default" : cleaned;
    }
}
