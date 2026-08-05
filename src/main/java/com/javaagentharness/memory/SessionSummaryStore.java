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

/**
 * 会话压缩摘要落盘：{@code workDir/.harness/state/<sessionId>/summary.md}。
 */
public final class SessionSummaryStore {

    private static final Logger log = LoggerFactory.getLogger(SessionSummaryStore.class);

    private SessionSummaryStore() {
    }

    public static Path summaryFile(String workDir, String sessionId) {
        Objects.requireNonNull(workDir, "workDir");
        Objects.requireNonNull(sessionId, "sessionId");
        return Paths.get(workDir)
                .resolve(".harness")
                .resolve("state")
                .resolve(sessionId)
                .resolve("summary.md");
    }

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
}
