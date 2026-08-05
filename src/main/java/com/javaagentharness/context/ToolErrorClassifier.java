package com.javaagentharness.context;

import com.javaagentharness.schema.ToolErrorCode;

import java.io.FileNotFoundException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.util.Locale;

/**
 * 将底层异常 / 进程输出映射为标准化 {@link ToolErrorCode}。
 * <p>
 * 工具内部应优先直接抛出带 Error Code 的 {@link ToolException}；
 * 本类仅负责桥接 OS / 进程等外部错误源。
 */
public final class ToolErrorClassifier {

    private ToolErrorClassifier() {
    }

    /**
     * 从异常链路解析错误码；若已是 {@link ToolException} 则直接取其 code。
     */
    public static ToolErrorCode fromThrowable(Throwable error) {
        if (error == null) {
            return ToolErrorCode.UNKNOWN;
        }
        if (error instanceof ToolException toolException) {
            return toolException.getCode();
        }

        Throwable cur = error;
        while (cur != null) {
            if (cur instanceof ToolException toolException) {
                return toolException.getCode();
            }
            if (cur instanceof NoSuchFileException || cur instanceof FileNotFoundException) {
                return ToolErrorCode.FILE_NOT_FOUND;
            }
            if (cur instanceof AccessDeniedException
                    || cur instanceof SecurityException) {
                return ToolErrorCode.PERMISSION_DENIED;
            }
            cur = cur.getCause();
        }

        return fromMessage(rootMessage(error));
    }

    /**
     * 从 bash 等软失败输出文本中识别可恢复错误码。
     */
    public static ToolErrorCode fromBashOutput(String output) {
        if (output == null || output.isBlank()) {
            return ToolErrorCode.UNKNOWN;
        }
        String lower = output.toLowerCase(Locale.ROOT);

        if (lower.contains("command not found")
                || output.contains("不是内部或外部命令")
                || lower.contains("not recognized as an internal or external command")) {
            return ToolErrorCode.BASH_COMMAND_NOT_FOUND;
        }
        if (output.contains("超时")
                || lower.contains("deadlineexceeded")
                || lower.contains("timed out")
                || lower.contains("timeout")) {
            return ToolErrorCode.BASH_TIMEOUT;
        }
        if (lower.contains("syntax error")) {
            return ToolErrorCode.BASH_SYNTAX_ERROR;
        }
        return ToolErrorCode.UNKNOWN;
    }

    /**
     * 对 IO 类英文/本地化消息做兜底映射（Windows / POSIX）。
     */
    public static ToolErrorCode fromMessage(String message) {
        if (message == null || message.isBlank()) {
            return ToolErrorCode.UNKNOWN;
        }
        String lower = message.toLowerCase(Locale.ROOT);

        if (lower.contains("no such file or directory")
                || lower.contains("the system cannot find the file")
                || lower.contains("the system cannot find the path")
                || message.contains("找不到文件")
                || message.contains("系统找不到指定的文件")
                || message.contains("系统找不到指定的路径")) {
            return ToolErrorCode.FILE_NOT_FOUND;
        }
        if (lower.contains("permission denied")
                || lower.contains("access is denied")
                || message.contains("拒绝访问")
                || message.contains("权限不够")
                || message.contains("没有权限")) {
            return ToolErrorCode.PERMISSION_DENIED;
        }
        return ToolErrorCode.UNKNOWN;
    }

    private static String rootMessage(Throwable error) {
        Throwable cur = error;
        String message = error.getMessage();
        while (cur.getCause() != null) {
            cur = cur.getCause();
            if (cur.getMessage() != null && !cur.getMessage().isBlank()) {
                message = cur.getMessage();
            }
        }
        return message == null ? "" : message;
    }
}
