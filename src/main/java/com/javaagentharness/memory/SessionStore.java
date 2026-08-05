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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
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
