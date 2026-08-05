package com.javaagentharness.tools;

import java.util.Locale;
import java.util.Set;

/**
 * bash 退出码与命令动词语义。
 * <p>
 * {@code grep}/{@code diff}/{@code test} 等用 exit 1 表达「无匹配 / 有差异 / 条件为假」，
 * 属命令协议上的正常结果，不应标成工具失败。
 * 探查型动词的失败也不应进入粗指纹累计（换参探查是正常手段）。
 */
public final class BashExitSemantics {

    /**
     * 探查型动词：失败不走 bash 粗指纹；精确指纹仍累计。
     */
    private static final Set<String> EXPLORATORY_VERBS = Set.of(
            "grep", "egrep", "fgrep", "rg", "ag", "ack",
            "find", "fd", "locate",
            "ls", "dir", "tree", "stat", "file", "which", "where", "type", "command",
            "cat", "head", "tail", "wc", "less", "more",
            "echo", "printf", "pwd", "whoami", "id", "env", "printenv", "uname",
            "diff", "cmp", "comm",
            "test", "[", "[[", "true", "false",
            "kubectl", "helm",
            "git"
    );

    /**
     * 仅当 exit == 1 时视为良性的动词；exit ≥ 2 仍为真正失败。
     */
    private static final Set<String> EXIT_ONE_IS_BENIGN = Set.of(
            "grep", "egrep", "fgrep", "rg", "ag", "ack",
            "diff", "cmp",
            "test", "[", "[["
    );

    private BashExitSemantics() {
    }

    /**
     * 从链式 bash 中提取主命令动词（跳过 cd/export，取最后一个有意义段）。
     * <p>
     * 管道内取左侧（如 {@code mvn compile | head} → {@code mvn}），供粗指纹识别「真正在干活」的命令。
     */
    public static String extractVerb(String command) {
        return extractVerb(command, false);
    }

    /**
     * 提取对进程退出码负责的动词：管道内取最右侧（bash 默认 pipeline status = 最后一命令）。
     * <p>
     * 例如 {@code printf x | grep nomatch} → {@code grep}。
     */
    public static String extractExitOwningVerb(String command) {
        return extractVerb(command, true);
    }

    private static String extractVerb(String command, boolean pipeTakeRight) {
        if (command == null || command.isBlank()) {
            return "unknown";
        }
        String[] segments = command.split("&&|;");
        for (int i = segments.length - 1; i >= 0; i--) {
            String segment = segments[i].trim();
            if (segment.isEmpty()) {
                continue;
            }
            int pipe = pipeTakeRight ? segment.lastIndexOf('|') : segment.indexOf('|');
            if (pipe >= 0) {
                segment = pipeTakeRight
                        ? segment.substring(pipe + 1).trim()
                        : segment.substring(0, pipe).trim();
            }
            String verb = firstMeaningfulToken(segment);
            if (verb != null) {
                return verb;
            }
        }
        return "unknown";
    }

    private static String firstMeaningfulToken(String segment) {
        String[] tokens = segment.split("\\s+");
        for (String token : tokens) {
            if (token.isEmpty()) {
                continue;
            }
            String lower = token.toLowerCase(Locale.ROOT);
            if ("cd".equals(lower) || "export".equals(lower) || "set".equals(lower)) {
                return null;
            }
            if (lower.startsWith("2>") || lower.startsWith(">") || lower.startsWith("<")) {
                continue;
            }
            int slash = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
            String base = slash >= 0 ? token.substring(slash + 1) : token;
            return base.toLowerCase(Locale.ROOT);
        }
        return null;
    }

    /**
     * 非零退出是否应按工具成功处理（不标 isError）。
     */
    public static boolean isBenignNonZero(String command, int exitCode) {
        if (exitCode != 1) {
            return false;
        }
        return EXIT_ONE_IS_BENIGN.contains(extractExitOwningVerb(command));
    }

    /** 该动词是否为探查型（粗指纹不累计）。 */
    public static boolean isExploratoryVerb(String verb) {
        if (verb == null || verb.isBlank()) {
            return false;
        }
        return EXPLORATORY_VERBS.contains(verb.toLowerCase(Locale.ROOT));
    }

    /** 人为可读的良性退出说明。 */
    public static String benignExitNote(String command, int exitCode) {
        String verb = extractExitOwningVerb(command);
        String meaning = switch (verb) {
            case "grep", "egrep", "fgrep", "rg", "ag", "ack" -> "未找到匹配";
            case "diff", "cmp" -> "文件存在差异";
            case "test", "[", "[[" -> "条件为假";
            default -> "命令协议上的否定结果";
        };
        return String.format(
                "[exit=%d，对 %s 属正常结果：%s]",
                exitCode, verb, meaning);
    }
}
