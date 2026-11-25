package com.javaagentharness.memory;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaagentharness.schema.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Session 历史的 JSONL 持久化：{@code workDir/.harness/sessions/<id>.jsonl}。
 * <p>
 * 追加写；加载时按行反序列化为 {@link Message}。损坏行跳过并打日志。
 */
public final class SessionStore {

    private static final Logger log = LoggerFactory.getLogger(SessionStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper()
            // 兼容历史 JSONL 里误写入的 Usage.present 等未知字段
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private SessionStore() {
    }

    /** 解析会话文件路径（不创建目录）。 */
    public static Path sessionFile(String workDir, String sessionId) {
        Objects.requireNonNull(workDir, "workDir");
        Objects.requireNonNull(sessionId, "sessionId");
        return Paths.get(workDir)
                .resolve(".harness")
                .resolve("sessions")
                .resolve(safeFileName(sessionId));
    }

    /** 从磁盘加载历史；文件不存在时返回空列表。 */
    public static List<Message> load(String workDir, String sessionId) {
        Path file = sessionFile(workDir, sessionId);
        if (!Files.isRegularFile(file)) {
            return Collections.emptyList();
        }
        List<Message> messages = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            int lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) {
                    continue;
                }
                try {
                    messages.add(MAPPER.readValue(line, Message.class));
                } catch (Exception e) {
                    log.warn("[SessionStore] 跳过损坏行 workDir={}, session={}, line={}: {}",
                            workDir, sessionId, lineNo, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.error("[SessionStore] 加载失败 workDir={}, session={}: {}",
                    workDir, sessionId, e.getMessage());
            return Collections.emptyList();
        }
        return messages;
    }

    /** 将消息以 JSONL 追加到磁盘；失败只记日志，不打断对话。 */
    public static void append(String workDir, String sessionId, List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        Path file = sessionFile(workDir, sessionId);
        try {
            Files.createDirectories(file.getParent());
            try (BufferedWriter writer = Files.newBufferedWriter(
                    file,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND)) {
                for (Message msg : messages) {
                    writer.write(MAPPER.writeValueAsString(msg));
                    writer.newLine();
                }
            }
        } catch (IOException e) {
            log.error("[SessionStore] 追加失败 workDir={}, session={}: {}",
                    workDir, sessionId, e.getMessage());
        }
    }

    /**
     * 这个工作区里最近修改的 CLI 会话 id。
     * 匹配 {@code cli-*.jsonl} 以及旧的默认会话 {@code cli_default_session.jsonl}。
     * 没有时返回 null。
     */
    public static String latestCliSessionId(String workDir) {
        Path dir = Paths.get(workDir).resolve(".harness").resolve("sessions");
        if (!Files.isDirectory(dir)) {
            return null;
        }
        Path best = null;
        FileTime bestTime = null;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.jsonl")) {
            for (Path file : stream) {
                String name = file.getFileName().toString();
                if (!name.startsWith("cli-") && !name.equals("cli_default_session.jsonl")) {
                    continue;
                }
                FileTime modified = Files.getLastModifiedTime(file);
                if (best == null || modified.compareTo(bestTime) > 0) {
                    best = file;
                    bestTime = modified;
                }
            }
        } catch (IOException e) {
            log.warn("[SessionStore] 查找 CLI 会话失败 workDir={}: {}", workDir, e.getMessage());
            return null;
        }
        if (best == null) {
            return null;
        }
        String name = best.getFileName().toString();
        return name.substring(0, name.length() - ".jsonl".length());
    }

    static String safeFileName(String sessionId) {
        String safe = sessionId.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
        if (safe.isBlank()) {
            safe = "session";
        }
        if (safe.length() > 180) {
            safe = safe.substring(0, 140) + "_" + Integer.toHexString(sessionId.hashCode());
        }
        return safe + ".jsonl";
    }
}
