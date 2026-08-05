package com.javaagentharness.context;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 从本地文件系统中加载并解析符合规范的技能模板。
 * <p>
 * 采用 Progressive Disclosure：System Prompt 只注入 name/description/path 索引，
 * 技能正文由 Agent 在命中后按需 {@code read_file} 读取。
 */
public final class SkillLoader {

    private static final Logger log = LoggerFactory.getLogger(SkillLoader.class);
    private final String workDir;

    public SkillLoader(String workDir) {
        this.workDir = Objects.requireNonNull(workDir, "workDir");
    }

    /**
     * 扫描 {@code .harness/skills} 目录，仅输出技能索引（不含正文）。
     * <p>
     * 目录不存在或解析结果过短时静默返回空串。
     */
    public String loadCatalog() {
        Path skillBaseDir = Paths.get(workDir, ".harness", "skills");
        if (!Files.exists(skillBaseDir)) {
            return "";
        }

        Path workDirPath = Paths.get(workDir).toAbsolutePath().normalize();
        List<Path> skillPaths;
        try (Stream<Path> walk = Files.walk(skillBaseDir)) {
            skillPaths = walk.filter(Files::isRegularFile)
                    .filter(path -> "SKILL.md".equals(path.getFileName().toString()))
                    .map(path -> path.toAbsolutePath().normalize())
                    .sorted()
                    .toList();
        } catch (IOException e) {
            log.warn("扫描技能目录失败: {}", skillBaseDir, e);
            return "";
        }

        StringBuilder entries = new StringBuilder();
        Set<String> skillNames = new HashSet<>();
        for (Path path : skillPaths) {
            try {
                Skill skill = parseSkillMd(Files.readString(path, StandardCharsets.UTF_8));
                if (!isValid(skill)) {
                    log.warn("跳过缺少有效 name 或 description 的技能: {}", path);
                    continue;
                }
                if (!skillNames.add(skill.name())) {
                    log.warn("跳过名称重复的技能 {}: {}", skill.name(), path);
                    continue;
                }

                String relativePath = workDirPath.relativize(path).toString().replace('\\', '/');
                entries.append("- **").append(skill.name()).append("**: ")
                        .append(skill.description()).append('\n');
                entries.append("  path: `").append(relativePath).append("`\n");
            } catch (IOException e) {
                log.warn("读取技能文件失败: {}", path, e);
            }
        }

        if (entries.isEmpty()) {
            return "";
        }

        StringBuilder catalog = new StringBuilder();
        catalog.append("\n### 可用专业技能索引 (Agent Skills)\n");
        catalog.append("以下仅为技能目录。当任务匹配某技能的 description 时，")
                .append("必须先用 read_file 读取其 path 指向的 SKILL.md 全文，再严格按正文执行；")
                .append("未命中时禁止预读正文。\n\n");
        catalog.append(entries);
        return catalog.toString();
    }

    private static boolean isValid(Skill skill) {
        return skill.name() != null
                && !skill.name().isBlank()
                && !"Unknown Skill".equals(skill.name())
                && skill.description() != null
                && !skill.description().isBlank()
                && !"No description provided.".equals(skill.description());
    }

    /** 极简解析带有 YAML Frontmatter 的 Markdown 内容。 */
    static Skill parseSkillMd(String content) {
        Skill skill = new Skill(
                "Unknown Skill",
                "No description provided.",
                content);

        if (!(content.startsWith("---\n") || content.startsWith("---\r\n"))) {
            return skill;
        }

        String[] parts = content.split("---", 3);
        if (parts.length != 3) {
            return skill;
        }

        String frontmatter = parts[1];
        String body = parts[2].trim();
        String name = skill.name();
        String description = skill.description();

        for (String line : frontmatter.split("\n")) {
            line = line.trim();
            if (line.startsWith("name:")) {
                name = line.substring("name:".length()).trim();
            } else if (line.startsWith("description:")) {
                description = line.substring("description:".length()).trim();
            }
        }

        return new Skill(name, description, body);
    }
}
