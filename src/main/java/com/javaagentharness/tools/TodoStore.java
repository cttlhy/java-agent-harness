package com.javaagentharness.tools;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Plan Mode 待办状态：落盘到 {@code .harness/state/<sessionId>/todos.json}。
 */
public final class TodoStore {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private TodoStore() {
    }

    public record TodoItem(String id, String content, String status) {
        public TodoItem {
            id = id == null ? "" : id.trim();
            content = content == null ? "" : content.trim();
            status = normalizeStatus(status);
        }

        public boolean isPending() {
            return "pending".equals(status) || "in_progress".equals(status);
        }
    }

    public static Path todosFile(String workDir, String sessionId) {
        return Path.of(workDir)
                .resolve(".harness")
                .resolve("state")
                .resolve(safe(sessionId))
                .resolve("todos.json");
    }

    public static List<TodoItem> load(String workDir, String sessionId) {
        Path file = todosFile(workDir, sessionId);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            List<TodoItemDto> dtos = MAPPER.readValue(file.toFile(), new TypeReference<List<TodoItemDto>>() {
            });
            if (dtos == null || dtos.isEmpty()) {
                return List.of();
            }
            List<TodoItem> items = new ArrayList<>(dtos.size());
            for (TodoItemDto dto : dtos) {
                items.add(dto.toItem());
            }
            return List.copyOf(items);
        } catch (IOException e) {
            return List.of();
        }
    }

    public static void save(String workDir, String sessionId, List<TodoItem> items) throws IOException {
        Objects.requireNonNull(items, "items");
        Path file = todosFile(workDir, sessionId);
        Files.createDirectories(file.getParent());
        List<TodoItemDto> dtos = new ArrayList<>(items.size());
        for (TodoItem item : items) {
            dtos.add(new TodoItemDto(item.id(), item.content(), item.status()));
        }
        MAPPER.writeValue(file.toFile(), dtos);
    }

    public static String formatSnapshot(String workDir, String sessionId) {
        List<TodoItem> items = load(workDir, sessionId);
        if (items.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("当前待办快照（由 harness 注入，请用 todo_write 更新）:\n");
        for (TodoItem item : items) {
            String mark = switch (item.status()) {
                case "completed" -> "[x]";
                case "in_progress" -> "[~]";
                case "cancelled" -> "[-]";
                default -> "[ ]";
            };
            sb.append("- ").append(mark).append(' ')
                    .append(item.id()).append(": ")
                    .append(item.content())
                    .append(" (").append(item.status()).append(")\n");
        }
        return sb.toString();
    }

    /** 构造注入用的 USER 消息；无待办时返回 null。 */
    public static Message snapshotMessage(String workDir, String sessionId) {
        String text = formatSnapshot(workDir, sessionId);
        if (text == null || text.isBlank()) {
            return null;
        }
        return new Message(Role.USER, "[TODO SNAPSHOT]\n" + text);
    }

    public static List<TodoItem> validateAndCopy(List<TodoItem> raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException("todos 不能为空");
        }
        List<TodoItem> out = new ArrayList<>(raw.size());
        for (TodoItem item : raw) {
            if (item.id().isBlank()) {
                throw new IllegalArgumentException("todo.id 不能为空");
            }
            if (item.content().isBlank()) {
                throw new IllegalArgumentException("todo.content 不能为空: " + item.id());
            }
            out.add(item);
        }
        return List.copyOf(out);
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return "pending";
        }
        String s = status.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "pending", "in_progress", "completed", "cancelled" -> s;
            case "done", "complete" -> "completed";
            case "doing", "progress" -> "in_progress";
            case "cancel", "canceled" -> "cancelled";
            default -> "pending";
        };
    }

    private static String safe(String sessionId) {
        String raw = sessionId == null || sessionId.isBlank() ? "default" : sessionId;
        String cleaned = raw.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
        return cleaned.isBlank() ? "default" : cleaned;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TodoItemDto(String id, String content, String status) {
        TodoItem toItem() {
            return new TodoItem(id, content, status);
        }
    }
}
