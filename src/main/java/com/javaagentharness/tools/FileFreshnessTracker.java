package com.javaagentharness.tools;

import com.javaagentharness.context.ToolException;
import com.javaagentharness.schema.ToolErrorCode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工作区级文件新鲜度缓存：记录模型通过 {@code read_file} 读取时的内容指纹，
 * 供 {@code edit_file} 在写入前校验文件未被外部改动。
 */
public final class FileFreshnessTracker {

    private static final ConcurrentHashMap<String, FileFreshnessTracker> BY_WORK_DIR =
            new ConcurrentHashMap<>();

    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();

    private FileFreshnessTracker() {
    }

    /** 获取（或创建）指定工作区的追踪器实例。 */
    public static FileFreshnessTracker forWorkDir(String workDir) {
        String key = normalizeKey(workDir);
        return BY_WORK_DIR.computeIfAbsent(key, k -> new FileFreshnessTracker());
    }

    /** 测试或进程退出时清理指定工作区缓存。 */
    public static void clearForWorkDir(String workDir) {
        BY_WORK_DIR.remove(normalizeKey(workDir));
    }

    /**
     * 在 {@code read_file} 成功后记录文件快照。
     *
     * @param resolvedPath 已通过沙箱校验的绝对路径
     * @param content      读取到的原始字节
     */
    public void record(Path resolvedPath, byte[] content) {
        String key = cacheKey(resolvedPath);
        long mtime = readLastModifiedMillis(resolvedPath);
        snapshots.put(key, new Snapshot(contentHash(content), mtime, Instant.now()));
    }

    /**
     * 在 {@code edit_file} 执行前校验：必须先 read，且自读取后内容未变。
     */
    public void requireFresh(Path resolvedPath, String displayPath) {
        String key = cacheKey(resolvedPath);
        Snapshot snapshot = snapshots.get(key);
        if (snapshot == null) {
            throw new ToolException(
                    ToolErrorCode.EDIT_FILE_NOT_READ,
                    "编辑前必须先调用 read_file 读取文件: " + displayPath);
        }

        long currentMtime = readLastModifiedMillis(resolvedPath);
        if (currentMtime != snapshot.lastModifiedMillis()) {
            throw staleException(displayPath);
        }

        byte[] current;
        try {
            current = Files.readAllBytes(resolvedPath);
        } catch (Exception e) {
            throw new ToolException(
                    ToolErrorCode.EDIT_FILE_STALE,
                    "无法读取文件以校验新鲜度，请重新 read_file: " + displayPath,
                    e);
        }

        if (!snapshot.contentHash().equals(contentHash(current))) {
            throw staleException(displayPath);
        }
    }

    /** 编辑成功后清除快照，强制下次编辑前重新读取。 */
    public void invalidate(Path resolvedPath) {
        snapshots.remove(cacheKey(resolvedPath));
    }

    private static ToolException staleException(String displayPath) {
        return new ToolException(
                ToolErrorCode.EDIT_FILE_STALE,
                "文件自上次 read_file 后已变更，请重新 read_file 后再 edit_file: " + displayPath);
    }

    private static String cacheKey(Path resolvedPath) {
        return resolvedPath.toAbsolutePath().normalize().toString();
    }

    private static long readLastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (Exception e) {
            return 0L;
        }
    }

    static String contentHash(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content));
        } catch (Exception e) {
            return HexFormat.of().formatHex(
                    Integer.toString(java.util.Arrays.hashCode(content)).getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String normalizeKey(String workDir) {
        return Path.of(workDir).toAbsolutePath().normalize().toString();
    }

    record Snapshot(String contentHash, long lastModifiedMillis, Instant readAt) {
    }
}
