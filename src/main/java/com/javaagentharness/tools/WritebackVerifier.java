package com.javaagentharness.tools;

import com.javaagentharness.context.RequestContext;
import com.javaagentharness.context.ToolException;
import com.javaagentharness.observability.Span;
import com.javaagentharness.observability.Trace;
import com.javaagentharness.schema.ToolErrorCode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 写后回读：把 POST 校验结果写入工具返回与当前 Span。
 */
final class WritebackVerifier {

    private WritebackVerifier() {
    }

    /**
     * 校验磁盘内容与期望完全一致；不一致则抛 {@link ToolErrorCode#POST_CHECK_FAILED}。
     *
     * @return 通过时追加到工具成功文案末尾的一行说明
     */
    static String requireExact(RequestContext context, Path path, String expected, String displayPath) {
        String actual;
        try {
            actual = Files.readString(path, StandardCharsets.UTF_8);
        } catch (Exception e) {
            record(context, "unread", displayPath);
            throw new ToolException(
                    ToolErrorCode.POST_CHECK_FAILED,
                    "写入后无法回读文件 " + displayPath + ": " + e.getMessage(),
                    e);
        }
        if (actual.equals(expected)) {
            record(context, "ok", displayPath);
            return String.format("[POST] 回读校验通过（%s，%d 字节）。", displayPath, actual.length());
        }
        record(context, "mismatch", displayPath);
        throw new ToolException(
                ToolErrorCode.POST_CHECK_FAILED,
                String.format(
                        "写入后回读与预期不符: %s（磁盘 %d 字节，预期 %d 字节）。不要假定写入已成功。",
                        displayPath,
                        actual.length(),
                        expected == null ? 0 : expected.length()));
    }

    private static void record(RequestContext context, String status, String displayPath) {
        Span span = Trace.spanOf(context);
        if (span == null) {
            return;
        }
        span.addAttribute("post_check", status);
        span.addAttribute("post_check_path", displayPath);
    }
}
