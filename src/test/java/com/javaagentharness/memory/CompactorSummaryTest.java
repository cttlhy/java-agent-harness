package com.javaagentharness.memory;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.provider.LLMProvider;
import com.javaagentharness.schema.GenerationResult;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolDefinition;
import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.schema.ToolOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CompactorSummaryTest {

    @TempDir
    Path workDir;

    @Test
    void hardJumpWritesStructuralSummaryWhenNoProvider() throws Exception {
        List<Message> msgs = paddedHistory(24);
        Compactor compactor = new Compactor(4);
        TokenBudget budget = new TokenBudget(80, 100, 40, 200);
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());

        List<Message> out = compactor.compactHardJump(
                msgs,
                budget,
                meter,
                List.of(),
                new CompactionContext(null, workDir.toString(), "sess-1"));

        assertThat(out.stream().anyMatch(m ->
                m.getRole() == Role.USER && m.getContent().contains("[会话压缩摘要]")
                        && m.getContent().contains("不是新的指令"))).isTrue();

        Path summaryFile = SessionSummaryStore.summaryFile(workDir.toString(), "sess-1");
        assertThat(Files.isRegularFile(summaryFile)).isTrue();
        String markdown = Files.readString(summaryFile, StandardCharsets.UTF_8);
        assertThat(markdown).contains("## Goal");
        assertThat(markdown).contains("## Completed");
        assertThat(markdown).contains("## Next action");
        assertThat(markdown).contains("Files touched");
    }

    @Test
    void structuralSummaryKeepsPriorGoalAndLatestNextAction() {
        String previous = """
                ## Goal
                - 把 version 改成 v2
                ## Next action
                - 旧的下一步
                """;
        String markdown = Compactor.structuralSummary(List.of(
                new Message(Role.USER, "后来的闲聊，不该覆盖目标"),
                new Message(Role.ASSISTANT, "下一步跑 mvn test")), previous);

        assertThat(Compactor.sectionBody(markdown, "Goal")).contains("把 version 改成 v2");
        assertThat(Compactor.sectionBody(markdown, "Goal")).doesNotContain("后来的闲聊");
        assertThat(Compactor.sectionBody(markdown, "Next action")).contains("下一步跑 mvn test");
        assertThat(Compactor.hasSection(markdown, "Goal")).isTrue();
        assertThat(Compactor.hasSection(markdown, "Next action")).isTrue();
    }

    @Test
    void ensureProgressSectionsFillsGoalWhenModelOmitsIt() {
        String filled = Compactor.ensureProgressSections(
                "## Completed\n- did thing\n## Conclusions\n- ok",
                List.of(new Message(Role.USER, "把 config 的 version 改成 v2"),
                        new Message(Role.ASSISTANT, "接着改文件")),
                null);

        assertThat(Compactor.sectionBody(filled, "Goal")).contains("version 改成 v2");
        assertThat(Compactor.sectionBody(filled, "Next action")).contains("接着改文件");
        assertThat(filled).contains("did thing");
    }

    @Test
    void hardJumpUsesLlmSummaryWhenProviderAvailable() throws Exception {
        List<Message> msgs = paddedHistory(24);
        Compactor compactor = new Compactor(4);
        TokenBudget budget = new TokenBudget(80, 100, 40, 200);
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());

        LLMProvider summaryProvider = (RequestContext ctx, List<Message> messages, List<ToolDefinition> tools) ->
                GenerationResult.of(
                        new Message(Role.ASSISTANT, "## Completed\n- did thing\n## Conclusions\n- ok"),
                        null);

        List<Message> out = compactor.compactHardJump(
                msgs,
                budget,
                meter,
                List.of(),
                new CompactionContext(summaryProvider, workDir.toString(), "sess-llm"));

        Message summary = out.stream()
                .filter(m -> m.getRole() == Role.USER && m.getContent().contains("[会话压缩摘要]"))
                .findFirst()
                .orElseThrow();
        assertThat(summary.getContent()).contains("did thing");
        assertThat(summary.getContent()).contains("## Goal");
        assertThat(summary.getContent()).contains("## Next action");

        String markdown = Files.readString(
                SessionSummaryStore.summaryFile(workDir.toString(), "sess-llm"),
                StandardCharsets.UTF_8);
        assertThat(markdown).contains("did thing");
        assertThat(Compactor.sectionBody(markdown, "Excluded")).contains("无");
    }

    @Test
    void excludedSectionKeepsFailureFactsAndIgnoresSuccessfulExitOne() {
        String prior = "bash: mvn test | UNKNOWN | BUILD FAILURE exact-needle-kept-verbatim-and-not-rewritten";
        String previous = """
                ## Goal
                - 修测试
                ## Excluded
                - %s
                """.formatted(prior);
        List<Message> doomed = List.of(
                bashCall("grep-1", "grep NOMATCH note.txt"),
                toolResult("grep-1", ToolOutcome.SUCCEEDED, null,
                        "执行报错: 进程退出码 1\n输出:\nBUILD FAILURE not-a-failure"),
                bashCall("mvn-2", "mvn -q test"),
                toolResult("mvn-2", ToolOutcome.FAILED, ToolErrorCode.UNKNOWN,
                        "Error executing bash: 执行报错: 进程退出码 1\n输出:\nTests run: 1 Failures: 1"),
                bashCall("sleep-1", "sleep 8"),
                toolResult("sleep-1", ToolOutcome.UNKNOWN, ToolErrorCode.BASH_TIMEOUT,
                        "输出:\n最终状态未知"));

        String markdown = Compactor.structuralSummary(doomed, previous);
        String excluded = Compactor.sectionBody(markdown, "Excluded");

        assertThat(excluded).contains(prior);
        assertThat(excluded).contains("bash: mvn -q test | UNKNOWN | Tests run: 1 Failures: 1");
        assertThat(excluded).contains("bash: sleep 8 | BASH_TIMEOUT | 最终状态未知");
        assertThat(excluded).doesNotContain("not-a-failure");
        assertThat(excluded).doesNotContain("grep NOMATCH");
    }

    @Test
    void modelWrittenExcludedSectionIsReplaced() {
        String model = """
                ## Goal
                - 修测试
                ## Excluded
                - 模型改写成：已经试过测试，失败了
                ## Next action
                - 继续查连接池
                """;
        String applied = Compactor.applyExcludedSection(
                model,
                List.of(
                        bashCall("mvn-1", "mvn test"),
                        toolResult("mvn-1", ToolOutcome.FAILED, ToolErrorCode.UNKNOWN,
                                "输出:\nBUILD FAILURE")),
                null);

        assertThat(applied).doesNotContain("模型改写成");
        assertThat(Compactor.sectionBody(applied, "Excluded"))
                .contains("bash: mvn test | UNKNOWN | BUILD FAILURE");
        assertThat(Compactor.sectionBody(applied, "Next action")).contains("继续查连接池");
        assertThat(Compactor.sectionBody(applied, "Goal")).contains("修测试");
    }

    @Test
    void excludedSectionDropsOldestWhenOverLimit() {
        StringBuilder previous = new StringBuilder("## Excluded\n");
        for (int i = 0; i < 8; i++) {
            previous.append("- prior-").append(i).append('\n');
        }
        String applied = Compactor.applyExcludedSection(
                "## Goal\n- 修测试",
                List.of(
                        bashCall("mvn-9", "mvn test"),
                        toolResult("mvn-9", ToolOutcome.FAILED, ToolErrorCode.UNKNOWN, "输出:\nnewest-failure")),
                previous.toString());
        String excluded = Compactor.sectionBody(applied, "Excluded");

        assertThat(excluded).doesNotContain("prior-0");
        assertThat(excluded).contains("prior-1");
        assertThat(excluded).contains("prior-7");
        assertThat(excluded).contains("newest-failure");
    }

    @Test
    void hardJumpSummaryCarriesExcludedFailure() throws Exception {
        List<Message> msgs = new ArrayList<>();
        msgs.add(new Message(Role.SYSTEM, "sys"));
        msgs.add(bashCall("mvn-old", "mvn test"));
        msgs.add(toolResult("mvn-old", ToolOutcome.FAILED, ToolErrorCode.UNKNOWN,
                "执行报错: 进程退出码 1\n输出:\nBUILD FAILURE from-round-25"));
        msgs.add(bashCall("grep-old", "grep NOMATCH note.txt"));
        msgs.add(toolResult("grep-old", ToolOutcome.SUCCEEDED, null, "BUILD FAILURE not-a-failure"));
        List<Message> padding = paddedHistory(24);
        msgs.addAll(padding.subList(1, padding.size()));

        new Compactor(4).compactHardJump(
                msgs,
                new TokenBudget(80, 100, 40, 200),
                new TokenMeter(ModelProfile.defaults()),
                List.of(),
                new CompactionContext(null, workDir.toString(), "sess-excluded"));

        String latest = SessionSummaryStore.latest(workDir.toString(), "sess-excluded");
        String excluded = Compactor.sectionBody(latest, "Excluded");
        assertThat(excluded).contains("bash: mvn test | UNKNOWN | BUILD FAILURE from-round-25");
        assertThat(excluded).doesNotContain("not-a-failure");
    }

    @Test
    void hardJumpMergesPreviousSummary() throws Exception {
        SessionSummaryStore.append(workDir.toString(), "sess-merge", "PRIOR-FACT-999");
        List<Message> msgs = paddedHistory(24);
        Compactor compactor = new Compactor(4);
        TokenBudget budget = new TokenBudget(80, 100, 40, 200);
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());

        compactor.compactHardJump(
                msgs,
                budget,
                meter,
                List.of(),
                new CompactionContext(null, workDir.toString(), "sess-merge"));

        String latest = SessionSummaryStore.latest(workDir.toString(), "sess-merge");
        assertThat(latest).contains("PRIOR-FACT-999");
        assertThat(latest).contains("## Completed");
    }

    private static Message bashCall(String id, String command) {
        return new Message(
                Role.ASSISTANT,
                "",
                List.of(new ToolCall(id, "bash",
                        JsonNodeFactory.instance.objectNode().put("command", command))),
                null);
    }

    private static Message toolResult(
            String id, ToolOutcome outcome, ToolErrorCode code, String content) {
        return new Message(Role.USER, content, null, id, null, outcome, code);
    }

    private static List<Message> paddedHistory(int pairs) {
        List<Message> msgs = new ArrayList<>();
        msgs.add(new Message(Role.SYSTEM, "sys"));
        for (int i = 0; i < pairs; i++) {
            msgs.add(new Message(Role.USER, "padding-" + i + "-" + "Z".repeat(200)));
            msgs.add(new Message(Role.ASSISTANT, "reply-" + i + "-" + "Y".repeat(200)));
        }
        return msgs;
    }
}
