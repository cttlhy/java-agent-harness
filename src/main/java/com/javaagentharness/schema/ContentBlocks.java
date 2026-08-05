package com.javaagentharness.schema;

import java.util.ArrayList;
import java.util.List;

/**
 * 将 {@link ContentBlock} 列表渲染为面向模型的纯文本（OpenAI tool message 兼容）。
 */
public final class ContentBlocks {

    private ContentBlocks() {
    }

    public static String renderText(List<ContentBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : blocks) {
            if (block == null) {
                continue;
            }
            if (block instanceof ContentBlock.Text text) {
                if (!sb.isEmpty() && !text.text().isEmpty()) {
                    sb.append('\n');
                }
                sb.append(text.text());
            } else if (block instanceof ContentBlock.FileRef ref) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append("完整 artifact 路径: ").append(ref.path());
                if (ref.byteSize() != null) {
                    sb.append(" (").append(ref.byteSize()).append(" bytes)");
                }
            } else if (block instanceof ContentBlock.Meta meta) {
                if (meta.entries().isEmpty()) {
                    continue;
                }
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                meta.entries().forEach((k, v) ->
                        sb.append('[').append(k).append("] ").append(v).append('\n'));
                if (!sb.isEmpty() && sb.charAt(sb.length() - 1) == '\n') {
                    sb.setLength(sb.length() - 1);
                }
            }
        }
        return sb.toString();
    }

    public static List<ContentBlock> textOnly(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        return List.of(new ContentBlock.Text(text));
    }

    public static List<ContentBlock> copyOf(List<ContentBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) {
            return List.of();
        }
        return List.copyOf(new ArrayList<>(blocks));
    }
}
