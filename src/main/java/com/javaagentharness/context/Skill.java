package com.javaagentharness.context;

/**
 * 从 SKILL.md 中解析出的标准化技能结构。
 */
public record Skill(
        String name,
        String description,
        /** Markdown 正文指令 */
        String body
) {
}
