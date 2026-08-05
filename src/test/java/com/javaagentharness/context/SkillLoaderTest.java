package com.javaagentharness.context;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class SkillLoaderTest {

    @TempDir
    Path workDir;

    @Test
    void catalogContainsOnlyMetadataInStablePathOrder() throws IOException {
        writeSkill("z-last", "z-skill", "最后一个技能", "SECRET_Z_BODY");
        writeSkill("a-first", "a-skill", "第一个技能", "SECRET_A_BODY");

        String catalog = new SkillLoader(workDir.toString()).loadCatalog();

        assertThat(catalog)
                .contains("**a-skill**: 第一个技能")
                .contains("path: `.harness/skills/a-first/SKILL.md`")
                .contains("**z-skill**: 最后一个技能")
                .doesNotContain("SECRET_A_BODY", "SECRET_Z_BODY");
        assertThat(catalog.indexOf("**a-skill**")).isLessThan(catalog.indexOf("**z-skill**"));
    }

    @Test
    void catalogSkipsInvalidAndDuplicateSkills() throws IOException {
        writeSkill("a-valid", "git-workflow", "Git 操作", "有效正文");
        writeSkill("b-duplicate", "git-workflow", "重复名称", "重复正文");
        Path invalid = workDir.resolve(".harness/skills/c-invalid/SKILL.md");
        Files.createDirectories(invalid.getParent());
        Files.writeString(invalid, "# 缺少 frontmatter");

        String catalog = new SkillLoader(workDir.toString()).loadCatalog();

        assertThat(catalog)
                .containsOnlyOnce("**git-workflow**")
                .doesNotContain("重复名称", "Unknown Skill");
    }

    @Test
    void emptyOrInvalidDirectoryProducesNoCatalog() throws IOException {
        Path invalid = workDir.resolve(".harness/skills/invalid/SKILL.md");
        Files.createDirectories(invalid.getParent());
        Files.writeString(invalid, "---\nname:\ndescription:\n---\n正文");

        assertThat(new SkillLoader(workDir.toString()).loadCatalog()).isEmpty();
    }

    private void writeSkill(String directory, String name, String description, String body)
            throws IOException {
        Path skillFile = workDir.resolve(".harness/skills").resolve(directory).resolve("SKILL.md");
        Files.createDirectories(skillFile.getParent());
        Files.writeString(skillFile, """
                ---
                name: %s
                description: %s
                ---
                %s
                """.formatted(name, description, body));
    }
}
