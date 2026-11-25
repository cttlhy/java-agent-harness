package com.javaagentharness.context;

import com.javaagentharness.schema.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PromptComposerTest {

    @TempDir
    Path workDir;

    @Test
    void loadsAgentsMdFromProjectHarnessDir() throws Exception {
        Path harnessDir = workDir.resolve(".harness");
        Files.createDirectories(harnessDir);
        Files.writeString(harnessDir.resolve("AGENTS.md"), "RULE_FROM_HARNESS", StandardCharsets.UTF_8);

        Message msg = new PromptComposer(workDir.toString()).build();
        assertTrue(msg.getContent().contains("RULE_FROM_HARNESS"));
        assertTrue(msg.getContent().contains("项目专属指南"));
        assertTrue(msg.getContent().contains("禁止原样重试"));
    }

    @Test
    void loadsAgentsMdFromWorkspaceRoot() throws Exception {
        Files.writeString(workDir.resolve("AGENTS.md"), "RULE_FROM_ROOT", StandardCharsets.UTF_8);

        Message msg = new PromptComposer(workDir.toString()).build();
        assertTrue(msg.getContent().contains("RULE_FROM_ROOT"));
    }

    @Test
    void appendsMultipleAgentsSourcesWithoutOverwrite() throws Exception {
        Path harnessDir = workDir.resolve(".harness");
        Files.createDirectories(harnessDir);
        Files.writeString(harnessDir.resolve("AGENTS.md"), "HARNESS_RULE", StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("AGENTS.md"), "ROOT_RULE", StandardCharsets.UTF_8);

        Message msg = new PromptComposer(workDir.toString()).build();
        assertTrue(msg.getContent().contains("HARNESS_RULE"));
        assertTrue(msg.getContent().contains("ROOT_RULE"));
    }

    @Test
    void environmentBlockContainsCwdAndDate() {
        Message msg = new PromptComposer(workDir.toString()).build();
        String content = msg.getContent();
        assertTrue(content.contains("# 环境信息"));
        assertTrue(content.contains("cwd:"));
        assertTrue(content.contains(workDir.toAbsolutePath().normalize().toString()));
        assertTrue(content.contains("date: " + LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)));
        assertTrue(content.contains("os:"));
    }

    @Test
    void candidatesPreferUserThenHarnessThenRoot() {
        PromptComposer composer = new PromptComposer(workDir.toString());
        var candidates = composer.agentsMdCandidates();
        assertTrue(candidates.size() >= 2);
        assertTrue(candidates.get(candidates.size() - 2).endsWith(Path.of(".harness", "AGENTS.md")));
        assertTrue(candidates.get(candidates.size() - 1).endsWith(Path.of("AGENTS.md")));
    }
}
