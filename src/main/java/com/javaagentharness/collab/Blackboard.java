package com.javaagentharness.collab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 多智能体共享黑板：按 topic 追加条目；可选落盘到 {@code .harness/board/<topic>.jsonl}。
 */
public final class Blackboard {

    private static final Logger log = LoggerFactory.getLogger(Blackboard.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 单 topic 最多保留条目数，防止无限膨胀。 */
    public static final int MAX_ENTRIES_PER_TOPIC = 50;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Entry>> topics = new ConcurrentHashMap<>();
    private final Path persistDir;

    public Blackboard() {
        this(null);
    }

    public Blackboard(Path persistDir) {
        this.persistDir = persistDir;
        if (persistDir != null) {
            loadFromDisk();
        }
    }

    public record Entry(String author, String content, Instant at) {
        public Entry {
            author = author == null || author.isBlank() ? "agent" : author.trim();
            content = content == null ? "" : content;
            at = at == null ? Instant.now() : at;
        }
    }

    /** 向 topic 追加一条发现。 */
    public Entry post(String topic, String author, String content) {
        String key = normalizeTopic(topic);
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("黑板内容不能为空");
        }
        Entry entry = new Entry(author, content.trim(), Instant.now());
        CopyOnWriteArrayList<Entry> list = topics.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
        synchronized (list) {
            list.add(entry);
            while (list.size() > MAX_ENTRIES_PER_TOPIC) {
                list.remove(0);
            }
        }
        appendToDisk(key, entry);
        return entry;
    }

    /** 读取 topic 全部条目（按时间升序）。 */
    public List<Entry> read(String topic) {
        return read(topic, Integer.MAX_VALUE);
    }

    /**
     * 读取 topic 最近 {@code limit} 条（按时间升序；limit≤0 视为全部）。
     */
    public List<Entry> read(String topic, int limit) {
        String key = normalizeTopic(topic);
        CopyOnWriteArrayList<Entry> list = topics.get(key);
        if (list == null) {
            return List.of();
        }
        synchronized (list) {
            if (list.isEmpty()) {
                return List.of();
            }
            if (limit <= 0 || limit >= list.size()) {
                return List.copyOf(list);
            }
            int from = list.size() - limit;
            return List.copyOf(list.subList(from, list.size()));
        }
    }

    /** 当前已有的 topic 列表。 */
    public List<String> topics() {
        List<String> keys = new ArrayList<>(topics.keySet());
        keys.sort(String::compareTo);
        return keys;
    }

    public void clear() {
        topics.clear();
    }

    private void appendToDisk(String topic, Entry entry) {
        if (persistDir == null) {
            return;
        }
        try {
            Files.createDirectories(persistDir);
            Path file = persistDir.resolve(safeTopicFile(topic) + ".jsonl");
            String line = toJsonLine(entry) + "\n";
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("[Blackboard] 落盘失败 topic={}: {}", topic, e.getMessage());
        }
    }

    private void loadFromDisk() {
        if (persistDir == null || !Files.isDirectory(persistDir)) {
            return;
        }
        try (var stream = Files.list(persistDir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".jsonl"))
                    .forEach(this::loadTopicFile);
        } catch (IOException e) {
            log.warn("[Blackboard] 加载落盘失败: {}", e.getMessage());
        }
    }

    private void loadTopicFile(Path file) {
        String name = file.getFileName().toString();
        String topic = name.substring(0, name.length() - ".jsonl".length());
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            CopyOnWriteArrayList<Entry> list = new CopyOnWriteArrayList<>();
            for (String line : lines) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                Entry entry = fromJsonLine(line);
                if (entry != null) {
                    list.add(entry);
                }
            }
            while (list.size() > MAX_ENTRIES_PER_TOPIC) {
                list.remove(0);
            }
            if (!list.isEmpty()) {
                topics.put(topic, list);
            }
        } catch (IOException e) {
            log.warn("[Blackboard] 读取 {} 失败: {}", file, e.getMessage());
        }
    }

    private static String toJsonLine(Entry entry) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("author", entry.author());
        node.put("content", entry.content());
        node.put("at", entry.at().toString());
        return node.toString();
    }

    private static Entry fromJsonLine(String line) {
        try {
            JsonNode node = MAPPER.readTree(line);
            String author = node.path("author").asText("agent");
            String content = node.path("content").asText("");
            Instant at = Instant.parse(node.path("at").asText(Instant.EPOCH.toString()));
            return new Entry(author, content, at);
        } catch (Exception e) {
            return null;
        }
    }

    private static String safeTopicFile(String topic) {
        return topic.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
    }

    private static String normalizeTopic(String topic) {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("topic 不能为空");
        }
        return topic.trim().toLowerCase();
    }
}
