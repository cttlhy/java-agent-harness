package com.javaagentharness.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.context.BackgroundRequestContext;
import com.javaagentharness.schema.ContentBlocks;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import com.javaagentharness.schema.ToolErrorCode;
import com.javaagentharness.schema.ToolOutcome;
import com.javaagentharness.tools.ArtifactStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class CompactorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workDir;

    @Test
    void underWatermarkReturnsSameList() {
        List<Message> msgs = List.of(
                new Message(Role.SYSTEM, "sys"),
                new Message(Role.USER, "hello"),
                new Message(Role.ASSISTANT, "hi"));
        Compactor compactor = new Compactor(10_000, 2);

        List<Message> out = compactor.compact(msgs);

        assertThat(out).isSameAs(msgs);
    }

    @Test
    void masksFarToolResultAndKeepsToolCall() {
        ObjectNode args = MAPPER.createObjectNode().put("path", "a.txt");
        String huge = "X".repeat(5_000);
        List<Message> msgs = new ArrayList<>();
        msgs.add(new Message(Role.SYSTEM, "sys"));
        msgs.add(new Message(Role.USER, "请读文件"));
        msgs.add(new Message(Role.ASSISTANT, null,
                List.of(new ToolCall("call_old", "read_file", args)), null));
        msgs.add(new Message(Role.USER, huge, null, "call_old"));
        msgs.add(new Message(Role.USER, "下一问"));
        msgs.add(new Message(Role.ASSISTANT, "答"));

        // soft 很低强制压缩；hard/target 抬高，只验证 degrade 不触发 trim
        Compactor compactor = new Compactor(2);
        TokenBudget budget = new TokenBudget(100, 50_000, 50, 60_000);
        List<Message> out = compactor.compact(msgs, budget, new TokenMeter(ModelProfile.defaults()));

        assertThat(out).isNotSameAs(msgs);
        assertThat(out.get(0).getContent()).isEqualTo("sys");
        assertThat(out.get(2).getToolCalls()).isNotNull().hasSize(1);
        assertThat(out.get(3).getContent()).contains("已省略");
        assertThat(out.get(3).getContent()).contains("tool_call_id=call_old");
        assertThat(out.get(3).getContent()).doesNotContain("artifact:");
        assertThat(out.get(3).getContent()).doesNotContain("XXXX");
        assertThat(out.get(4).getContent()).isEqualTo("下一问");
    }

    @Test
    void headTailTruncatesLongToolResultInWorkingMemory() {
        String body = "HEADSTART" + "M".repeat(2_000) + "TAILEND!!";
        List<Message> msgs = List.of(
                new Message(Role.SYSTEM, "sys"),
                new Message(Role.USER, "读日志"),
                new Message(Role.USER, body, null, "call_near"),
                new Message(Role.ASSISTANT, "看完了"));

        Compactor compactor = new Compactor(10);
        TokenBudget budget = new TokenBudget(50, 50_000, 20, 60_000);
        List<Message> out = compactor.compact(msgs, budget, new TokenMeter(ModelProfile.defaults()));

        Message truncated = out.stream()
                .filter(m -> "call_near".equals(m.getToolCallId()))
                .findFirst()
                .orElseThrow();
        assertThat(truncated.getContent()).startsWith("HEADSTART");
        assertThat(truncated.getContent()).endsWith("TAILEND!!");
        assertThat(truncated.getContent()).contains("内容过长，中间");
        assertThat(truncated.getContent().length()).isLessThan(body.length());
    }

    @Test
    void nearTruncationNeverGrowsContentAtBoundary() {
        // 内容长度刚刚越过 1000 字符阈值：截断后拼上提示语，极易“越压越大”
        String body = "H".repeat(1001);
        List<Message> msgs = List.of(
                new Message(Role.SYSTEM, "sys"),
                new Message(Role.USER, "读日志"),
                new Message(Role.USER, body, null, "call_near"),
                new Message(Role.ASSISTANT, "看完了"));

        Compactor compactor = new Compactor(10);
        TokenBudget budget = new TokenBudget(50, 50_000, 20, 60_000);
        List<Message> out = compactor.compact(msgs, budget, new TokenMeter(ModelProfile.defaults()));

        Message truncated = out.stream()
                .filter(m -> "call_near".equals(m.getToolCallId()))
                .findFirst()
                .orElseThrow();

        // 不变量：任何“压缩”步骤都不应让内容变得更长
        assertThat(truncated.getContent().length())
                .as("边界处头尾截断不应让内容反而变长")
                .isLessThanOrEqualTo(body.length());
    }

    @Test
    void foldsFarAssistantThinking() {
        List<Message> msgs = List.of(
                new Message(Role.SYSTEM, "sys"),
                new Message(Role.USER, "问1"),
                new Message(Role.ASSISTANT, "A".repeat(300)),
                new Message(Role.USER, "问2"),
                new Message(Role.ASSISTANT, "短答"));

        Compactor compactor = new Compactor(2);
        TokenBudget budget = new TokenBudget(50, 50_000, 20, 60_000);
        List<Message> out = compactor.compact(msgs, budget, new TokenMeter(ModelProfile.defaults()));

        assertThat(out.get(2).getContent()).isEqualTo("…[早期的推理思考过程已折叠]…");
        assertThat(out.get(4).getContent()).isEqualTo("短答");
    }

    @Test
    void leavesShortFarToolResultUntouched() {
        List<Message> msgs = List.of(
                new Message(Role.SYSTEM, "sys"),
                new Message(Role.USER, "ok", null, "c1"),
                new Message(Role.USER, "下一问"),
                new Message(Role.ASSISTANT, "答"));

        Compactor compactor = new Compactor(2);
        TokenBudget budget = new TokenBudget(10, 50_000, 5, 60_000);
        List<Message> out = compactor.compact(msgs, budget, new TokenMeter(ModelProfile.defaults()));

        assertThat(out.get(1).getContent()).isEqualTo("ok");
    }

    @Test
    void maskedFarToolResultPointsAtDerivedArtifact() {
        ObjectNode args = MAPPER.createObjectNode().put("path", "a.txt");
        String huge = "X".repeat(5_000);
        List<Message> msgs = new ArrayList<>();
        msgs.add(new Message(Role.SYSTEM, "sys"));
        msgs.add(new Message(Role.USER, "请读文件"));
        msgs.add(new Message(Role.ASSISTANT, null,
                List.of(new ToolCall("call_old", "read_file", args)), null));
        msgs.add(new Message(Role.USER, huge, null, "call_old"));
        msgs.add(new Message(Role.USER, "下一问"));
        msgs.add(new Message(Role.ASSISTANT, "答"));

        Compactor compactor = new Compactor(2);
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());
        int full = meter.estimatePromptTokens(msgs, List.of());
        TokenBudget budget = new TokenBudget(1, full, full, full);
        List<Message> out = compactor.compactHardJump(
                msgs,
                budget,
                meter,
                List.of(),
                new CompactionContext(null, workDir.toString(), "sess-1"));

        String expected = ArtifactStore.artifactPath(workDir.toString(), "sess-1", "call_old").toString();
        assertThat(out.get(3).getContent()).contains("tool_call_id=call_old");
        assertThat(out.get(3).getContent()).contains("已省略");
        assertThat(out.get(3).getContent()).doesNotContain("artifact:");
        assertThat(out.get(3).getContent()).doesNotContain(expected);
        assertThat(out.get(3).getContent()).doesNotContain("XXXX");
        assertThat(Files.exists(Path.of(expected))).isFalse();
    }

    @Test
    void maskPrefersEmbeddedArtifactPath() {
        String body = "HEAD\n完整 artifact 路径: D:/real/already.txt (9000 bytes)\n" + "Y".repeat(400);
        Message msg = new Message(Role.USER, body, null, "call_old");

        assertThat(Compactor.archivePath(body, workDir.toString(), "sess-1", "call_old"))
                .isEqualTo("D:/real/already.txt");
        assertThat(Compactor.maskedToolResult(msg, body, workDir.toString(), "sess-1"))
                .contains("artifact: D:/real/already.txt")
                .doesNotContain(workDir.toString());
    }

    @Test
    void placeholderFileKeepsKeyFromMiddleOfThreeThousandCharToolOutput() throws Exception {
        // 3000 字符低于 ArtifactStore 的 8000 字节溢出阈值，正文里不会自带真实路径。
        // 关键信息放在正中间：头尾截断和整段掩码都会把它从上下文里拿掉。
        String key = "NEEDLE-9f3c2a";
        String body = outputWithKeyInMiddle(3_000, key);
        int mid = body.length() / 2;
        assertThat(body).hasSize(3_000);
        assertThat(body.substring(mid - key.length(), mid + key.length())).contains(key);

        Message masked = compactToolOutput(
                "call_mid", "sess-mid", body, Compactor.DEFAULT_RETAIN_LAST_MSGS,
                ToolOutcome.FAILED, ToolErrorCode.FILE_NOT_FOUND);
        assertThat(masked.getContent())
                .contains("早期的工具输出已被系统强制清理")
                .contains("tool_call_id=call_mid")
                .contains("artifact:")
                .doesNotContain(key);

        String archive = artifactPathFromPlaceholder(masked.getContent());
        Path file = Path.of(archive);
        assertThat(file)
                .as("占位符指向的文件必须存在: %s", archive)
                .isRegularFile();
        assertThat(Files.readString(file, StandardCharsets.UTF_8))
                .as("落盘内容必须包含正中间的关键信息")
                .contains(key);
    }

    @Test
    void placeholderFileExistsWhenToolOutputExceedsSpillThreshold() throws Exception {
        String key = "NEEDLE-over-8k";
        String toolCallId = "call_over";
        String sessionId = "sess-over";
        int length = ArtifactStore.SPILL_THRESHOLD_BYTES + 1;
        String body = outputWithKeyInMiddle(length, key);
        assertThat(body.getBytes(StandardCharsets.UTF_8).length)
                .isGreaterThan(ArtifactStore.SPILL_THRESHOLD_BYTES);

        String spilled = ContentBlocks.renderText(ArtifactStore.spillToBlocks(
                workDir.toString(),
                BackgroundRequestContext.INSTANCE.withSessionId(sessionId),
                toolCallId,
                body));
        assertThat(spilled).contains("完整 artifact 路径:").doesNotContain(key);

        Message masked = compactToolOutput(toolCallId, sessionId, spilled, Compactor.DEFAULT_RETAIN_LAST_MSGS);
        assertThat(masked.getContent())
                .contains("早期的工具输出已被系统强制清理")
                .contains("artifact:")
                .doesNotContain(key);

        String archive = artifactPathFromPlaceholder(masked.getContent());
        Path file = Path.of(archive);
        assertThat(file)
                .as("对照：超过 8000 字节时占位符指向的文件必须存在: %s", archive)
                .isRegularFile();
        assertThat(Files.readString(file, StandardCharsets.UTF_8))
                .as("落盘内容必须包含正中间的关键信息")
                .contains(key);
    }

    @Test
    void protectedZoneThreeThousandCharOutputKeepsMiddleKeyRecoverable() throws Exception {
        String key = "NEEDLE-near-2";
        String body = outputWithKeyInMiddle(3_000, key);
        int mid = body.length() / 2;
        assertThat(body).hasSize(3_000);
        assertThat(body.substring(mid - key.length(), mid + key.length())).contains(key);

        // 只追加 3 轮，总消息数远小于默认保护区 40，工具输出留在最近保护区内。
        Message kept = compactToolOutput(
                "call_near", "sess-near", body, 3,
                ToolOutcome.FAILED, ToolErrorCode.FILE_NOT_FOUND);
        String content = kept.getContent();
        boolean inText = content.contains(key);
        String archive = content.contains("artifact: ") ? artifactPathFromPlaceholder(content) : null;
        boolean inFile = archive != null
                && Files.isRegularFile(Path.of(archive))
                && Files.readString(Path.of(archive), StandardCharsets.UTF_8).contains(key);
        assertThat(inText || inFile)
                .as("保护区内压缩后应能找回 %s。正文含标记=%s，占位路径=%s", key, inText, archive)
                .isTrue();
    }

    @Test
    void succeededFarToolOutputOmitsWithoutInventingPath() {
        String key = "NEEDLE-ok";
        String body = outputWithKeyInMiddle(3_000, key);
        Message masked = compactToolOutput(
                "call_ok", "sess-ok", body, Compactor.DEFAULT_RETAIN_LAST_MSGS,
                ToolOutcome.SUCCEEDED, null);

        assertThat(masked.getContent()).contains("已省略").contains("tool_call_id=call_ok");
        assertThat(masked.getContent()).doesNotContain("artifact:");
        assertThat(masked.getOutcome()).isEqualTo(ToolOutcome.SUCCEEDED);
        assertThat(masked.getErrorCode()).isNull();
        Path derived = ArtifactStore.artifactPath(workDir.toString(), "sess-ok", "call_ok");
        assertThat(Files.exists(derived)).isFalse();
    }

    @Test
    void unknownOutcomeIsPreservedLikeFailure() throws Exception {
        String key = "NEEDLE-unknown";
        String body = outputWithKeyInMiddle(3_000, key);
        Message masked = compactToolOutput(
                "call_unk", "sess-unk", body, Compactor.DEFAULT_RETAIN_LAST_MSGS,
                ToolOutcome.UNKNOWN, ToolErrorCode.UNKNOWN);

        assertThat(masked.getOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
        assertThat(masked.getErrorCode()).isEqualTo(ToolErrorCode.UNKNOWN);
        assertThat(masked.getContent())
                .contains("早期的工具输出已被系统强制清理")
                .contains("artifact:")
                .doesNotContain(key);
        String archive = artifactPathFromPlaceholder(masked.getContent());
        assertThat(Files.readString(Path.of(archive), StandardCharsets.UTF_8)).contains(key);
    }

    @Test
    void failureSpillIsNotRepeatedAndKeepsMarkers() throws Exception {
        String key = "NEEDLE-twice";
        String toolCallId = "call_twice";
        String sessionId = "sess-twice";
        String body = outputWithKeyInMiddle(3_000, key);
        List<Message> once = compactHistory(
                toolCallId, sessionId, body, Compactor.DEFAULT_RETAIN_LAST_MSGS,
                ToolOutcome.FAILED, ToolErrorCode.FILE_NOT_FOUND);

        TokenMeter meter = new TokenMeter(ModelProfile.defaults());
        int full = meter.estimatePromptTokens(once, List.of());
        List<Message> twice = Compactor.withDefaults().compactHardJump(
                once,
                new TokenBudget(1, full, full, full),
                meter,
                List.of(),
                new CompactionContext(null, workDir.toString(), sessionId));

        Message masked = twice.stream()
                .filter(m -> toolCallId.equals(m.getToolCallId()))
                .findFirst()
                .orElseThrow();
        assertThat(masked.getOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(masked.getErrorCode()).isEqualTo(ToolErrorCode.FILE_NOT_FOUND);
        String archive = artifactPathFromPlaceholder(masked.getContent());
        assertThat(Files.readString(Path.of(archive), StandardCharsets.UTF_8)).isEqualTo(body);
        Path artifactDir = workDir.resolve(".harness").resolve("artifacts");
        try (Stream<Path> walk = Files.walk(artifactDir)) {
            assertThat(walk.filter(Files::isRegularFile)).hasSize(1);
        }
    }

    @Test
    void failureTextThatMentionsArtifactStillSpillsWhenFileIsMissing() throws Exception {
        String key = "NEEDLE-literal";
        String fake = "artifact: C:/no/such/missing.txt]";
        String core = fake + key;
        int left = (3_000 - core.length()) / 2;
        String body = "A".repeat(left) + core + "B".repeat(3_000 - left - core.length());
        String toolCallId = "call_literal";
        String sessionId = "sess-literal";

        Message masked = compactToolOutput(
                toolCallId, sessionId, body, Compactor.DEFAULT_RETAIN_LAST_MSGS,
                ToolOutcome.FAILED, ToolErrorCode.FILE_NOT_FOUND);

        String archive = artifactPathFromPlaceholder(masked.getContent());
        assertThat(archive).doesNotContain("no/such");
        assertThat(Path.of(archive)).isRegularFile();
        assertThat(Files.readString(Path.of(archive), StandardCharsets.UTF_8))
                .contains(key)
                .contains(fake);
        assertThat(Files.exists(Path.of("C:/no/such/missing.txt"))).isFalse();
        Path spilled = ArtifactStore.artifactPath(workDir.toString(), sessionId, toolCallId);
        assertThat(spilled).isRegularFile();
    }

    @Test
    void writeFailureKeepsOriginalFailureOutput() throws Exception {
        Path blocked = workDir.resolve("blocked");
        Files.writeString(blocked, "not-a-directory");
        String key = "NEEDLE-nowrite";
        String body = outputWithKeyInMiddle(3_000, key);
        String toolCallId = "call_io";
        String sessionId = "sess-io";

        List<Message> msgs = new ArrayList<>();
        msgs.add(new Message(Role.SYSTEM, "sys"));
        msgs.add(new Message(Role.USER, "看失败输出"));
        msgs.add(new Message(Role.ASSISTANT, null,
                List.of(new ToolCall(toolCallId, "bash", MAPPER.createObjectNode().put("command", "echo"))),
                null));
        msgs.add(new Message(Role.USER, body, null, toolCallId, null,
                ToolOutcome.FAILED, ToolErrorCode.FILE_NOT_FOUND));
        for (int i = 0; i < Compactor.DEFAULT_RETAIN_LAST_MSGS; i++) {
            msgs.add(new Message(Role.USER, "无关-" + i));
            msgs.add(new Message(Role.ASSISTANT, "略"));
        }

        TokenMeter meter = new TokenMeter(ModelProfile.defaults());
        int full = meter.estimatePromptTokens(msgs, List.of());
        List<Message> out = Compactor.withDefaults().compactHardJump(
                msgs,
                new TokenBudget(1, full, full, full),
                meter,
                List.of(),
                new CompactionContext(null, blocked.toString(), sessionId));

        Message kept = out.stream()
                .filter(m -> toolCallId.equals(m.getToolCallId()))
                .findFirst()
                .orElseThrow();
        assertThat(kept.getContent()).isEqualTo(body);
        assertThat(kept.getOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(kept.getErrorCode()).isEqualTo(ToolErrorCode.FILE_NOT_FOUND);
        assertThat(Files.exists(ArtifactStore.artifactPath(blocked.toString(), sessionId, toolCallId)))
                .isFalse();
    }

    @Test
    void softPathKeepsOverlongFailureWithoutInventingPath() {
        String key = "NEEDLE-soft";
        String body = outputWithKeyInMiddle(3_000, key);
        String toolCallId = "call_soft";
        List<Message> msgs = new ArrayList<>();
        msgs.add(new Message(Role.SYSTEM, "sys"));
        msgs.add(new Message(Role.USER, "看失败输出"));
        msgs.add(new Message(Role.ASSISTANT, null,
                List.of(new ToolCall(toolCallId, "bash", MAPPER.createObjectNode().put("command", "echo"))),
                null));
        msgs.add(new Message(Role.USER, body, null, toolCallId, null,
                ToolOutcome.FAILED, ToolErrorCode.FILE_NOT_FOUND));
        msgs.add(new Message(Role.USER, "下一问"));
        msgs.add(new Message(Role.ASSISTANT, "答"));

        Compactor compactor = new Compactor(2);
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());
        int full = meter.estimatePromptTokens(msgs, List.of());
        TokenBudget budget = new TokenBudget(1, full + 10_000, full, full + 10_000);
        List<Message> out = compactor.compact(msgs, budget, meter, List.of());

        Message kept = out.stream()
                .filter(m -> toolCallId.equals(m.getToolCallId()))
                .findFirst()
                .orElseThrow();
        assertThat(kept.getContent()).isEqualTo(body).doesNotContain("artifact:");
        assertThat(kept.getOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(kept.getErrorCode()).isEqualTo(ToolErrorCode.FILE_NOT_FOUND);
        assertThat(Files.exists(workDir.resolve(".harness").resolve("artifacts"))).isFalse();
    }

    @Test
    void failureWithinOneThousandCharsDoesNotCreateFile() throws Exception {
        String body = outputWithKeyInMiddle(1_000, "NEEDLE-short");
        assertThat(body).hasSize(1_000);
        String toolCallId = "call_short";
        String sessionId = "sess-short";

        Message kept = compactToolOutput(
                toolCallId, sessionId, body, Compactor.DEFAULT_RETAIN_LAST_MSGS,
                ToolOutcome.FAILED, ToolErrorCode.FILE_NOT_FOUND);

        assertThat(kept.getContent()).isEqualTo(body).doesNotContain("artifact:");
        assertThat(Files.exists(ArtifactStore.artifactPath(workDir.toString(), sessionId, toolCallId)))
                .isFalse();
        assertThat(Files.exists(workDir.resolve(".harness").resolve("artifacts"))).isFalse();
    }

    @Test
    void failureTextPointingAtAnotherRealFileStillSpills() throws Exception {
        Path foreign = workDir.resolve("foreign-real.txt");
        Files.writeString(foreign, "not-the-tool-output", StandardCharsets.UTF_8);
        String foreignPath = foreign.toAbsolutePath().normalize().toString();
        String key = "NEEDLE-foreign";
        String pointer = "artifact: " + foreignPath + "]";
        String core = pointer + key;
        int left = (3_000 - core.length()) / 2;
        String body = "A".repeat(left) + core + "B".repeat(3_000 - left - core.length());
        String toolCallId = "call_foreign";
        String sessionId = "sess-foreign";

        Message masked = compactToolOutput(
                toolCallId, sessionId, body, Compactor.DEFAULT_RETAIN_LAST_MSGS,
                ToolOutcome.FAILED, ToolErrorCode.FILE_NOT_FOUND);

        Path spilled = ArtifactStore.artifactPath(workDir.toString(), sessionId, toolCallId)
                .toAbsolutePath()
                .normalize();
        String archive = artifactPathFromPlaceholder(masked.getContent());
        assertThat(Path.of(archive).toAbsolutePath().normalize()).isEqualTo(spilled);
        assertThat(archive).doesNotContain("foreign-real");
        assertThat(spilled).isRegularFile();
        assertThat(Files.readString(spilled, StandardCharsets.UTF_8)).contains(key).contains(pointer);
        assertThat(Files.readString(foreign, StandardCharsets.UTF_8)).isEqualTo("not-the-tool-output");
    }

    @Test
    void missingSessionDirectoryDoesNotAcceptExistingFile() throws Exception {
        Path foreign = workDir.resolve("outside-before-dir.txt");
        Files.writeString(foreign, "OUTSIDE-BEFORE-DIR", StandardCharsets.UTF_8);
        String toolCallId = "call_nodir";
        String sessionId = "sess-nodir";
        Path sessionDir = ArtifactStore.artifactPath(workDir.toString(), sessionId, "probe").getParent();
        assertThat(Files.exists(sessionDir)).isFalse();

        String key = "NEEDLE-nodir";
        String cited = foreign.toRealPath().toString();
        String pointer = "artifact: " + cited + "]";
        String core = pointer + key;
        int left = (3_000 - core.length()) / 2;
        String body = "A".repeat(left) + core + "B".repeat(3_000 - left - core.length());

        Message masked = compactToolOutput(
                toolCallId, sessionId, body, Compactor.DEFAULT_RETAIN_LAST_MSGS,
                ToolOutcome.FAILED, ToolErrorCode.FILE_NOT_FOUND);

        Path spilled = ArtifactStore.artifactPath(workDir.toString(), sessionId, toolCallId)
                .toAbsolutePath()
                .normalize();
        assertThat(Path.of(artifactPathFromPlaceholder(masked.getContent())).toRealPath())
                .isEqualTo(spilled.toRealPath());
        assertThat(spilled).isRegularFile();
        assertThat(Files.readString(spilled, StandardCharsets.UTF_8)).contains(key);
        assertThat(Files.readString(foreign, StandardCharsets.UTF_8)).isEqualTo("OUTSIDE-BEFORE-DIR");
        assertThat(masked.getContent()).doesNotContain("outside-before-dir");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void failureTextWithDifferentCaseSessionPathIsReused() throws Exception {
        String toolCallId = "call_case";
        String sessionId = "sess-case";
        String original = "FULL-CASE-CONTENT";
        Path file = ArtifactStore.write(workDir.toString(), sessionId, toolCallId, original);
        String flipped = flipPathCase(file.toString());

        Message masked = compactCiting(toolCallId, sessionId, flipped, "NEEDLE-case");

        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo(original);
        assertThat(Path.of(artifactPathFromPlaceholder(masked.getContent())).toRealPath())
                .isEqualTo(file.toRealPath());
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void failureTextWithWindowsShortSessionPathIsReused() throws Exception {
        String toolCallId = "call_shortname";
        String sessionId = "sess-shortname";
        String original = "FULL-SHORT-CONTENT";
        Path file = ArtifactStore.write(workDir.toString(), sessionId, toolCallId, original);
        String shortName = windowsShortPath(file);
        assertThat(shortName).isNotEqualTo(file.toAbsolutePath().normalize().toString());
        assertThat(Path.of(shortName).toAbsolutePath().normalize()
                .startsWith(file.getParent().toAbsolutePath().normalize())).isFalse();

        Message masked = compactCiting(toolCallId, sessionId, shortName, "NEEDLE-shortname");

        assertThat(Files.readString(file, StandardCharsets.UTF_8)).isEqualTo(original);
        assertThat(Path.of(artifactPathFromPlaceholder(masked.getContent())).toRealPath())
                .isEqualTo(file.toRealPath());
    }

    private Message compactToolOutput(
            String toolCallId, String sessionId, String body, int laterTurns) {
        return compactToolOutput(toolCallId, sessionId, body, laterTurns, null, null);
    }

    private Message compactToolOutput(
            String toolCallId,
            String sessionId,
            String body,
            int laterTurns,
            ToolOutcome outcome,
            ToolErrorCode errorCode) {
        return compactHistory(toolCallId, sessionId, body, laterTurns, outcome, errorCode).stream()
                .filter(m -> toolCallId.equals(m.getToolCallId()))
                .findFirst()
                .orElseThrow();
    }

    private List<Message> compactHistory(
            String toolCallId,
            String sessionId,
            String body,
            int laterTurns,
            ToolOutcome outcome,
            ToolErrorCode errorCode) {
        List<Message> msgs = new ArrayList<>();
        msgs.add(new Message(Role.SYSTEM, "sys"));
        msgs.add(new Message(Role.USER, "跑命令并记住输出正中间的标记"));
        msgs.add(new Message(Role.ASSISTANT, null,
                List.of(new ToolCall(toolCallId, "bash", MAPPER.createObjectNode().put("command", "echo"))),
                null));
        msgs.add(new Message(Role.USER, body, null, toolCallId, null, outcome, errorCode));
        for (int i = 0; i < laterTurns; i++) {
            msgs.add(new Message(Role.USER, "无关-" + i));
            msgs.add(new Message(Role.ASSISTANT, "略"));
        }

        Compactor compactor = Compactor.withDefaults();
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());
        int full = meter.estimatePromptTokens(msgs, List.of());
        // hard 取当前估算值，保证触发大跳；target 同样取满，避免裁剪把这条工具输出删掉。
        TokenBudget budget = new TokenBudget(1, full, full, full);
        return compactor.compactHardJump(
                msgs,
                budget,
                meter,
                List.of(),
                new CompactionContext(null, workDir.toString(), sessionId));
    }

    private static String outputWithKeyInMiddle(int length, String key) {
        int left = (length - key.length()) / 2;
        int right = length - key.length() - left;
        return "A".repeat(left) + key + "B".repeat(right);
    }

    private Message compactCiting(String toolCallId, String sessionId, String citedPath, String key) {
        String pointer = "artifact: " + citedPath + "]";
        String core = pointer + key;
        int length = Math.max(3_000, core.length() + 400);
        int left = (length - core.length()) / 2;
        String body = "A".repeat(left) + core + "B".repeat(length - left - core.length());
        return compactToolOutput(
                toolCallId, sessionId, body, Compactor.DEFAULT_RETAIN_LAST_MSGS,
                ToolOutcome.FAILED, ToolErrorCode.FILE_NOT_FOUND);
    }

    private static String flipPathCase(String path) {
        StringBuilder flipped = new StringBuilder(path.length());
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (Character.isUpperCase(c)) {
                flipped.append(Character.toLowerCase(c));
            } else if (Character.isLowerCase(c)) {
                flipped.append(Character.toUpperCase(c));
            } else {
                flipped.append(c);
            }
        }
        return flipped.toString();
    }

    private static String windowsShortPath(Path file) throws Exception {
        Process process = new ProcessBuilder(
                "cmd", "/c", "for %I in (\"" + file.toAbsolutePath().normalize() + "\") do @echo %~sI")
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        int exit = process.waitFor();
        assertThat(exit).isZero();
        assertThat(output).isNotBlank();
        return output;
    }

    private static String artifactPathFromPlaceholder(String placeholder) {
        String mark = "artifact: ";
        int start = placeholder.indexOf(mark);
        assertThat(start).isGreaterThanOrEqualTo(0);
        int end = placeholder.indexOf(']', start);
        assertThat(end).isGreaterThan(start);
        return placeholder.substring(start + mark.length(), end);
    }

    @Test
    void hardWatermarkTrimsOldestMessagesTowardTarget() {
        List<Message> msgs = new ArrayList<>();
        msgs.add(new Message(Role.SYSTEM, "sys"));
        for (int i = 0; i < 20; i++) {
            msgs.add(new Message(Role.USER, "padding-" + i + "-" + "Z".repeat(200)));
            msgs.add(new Message(Role.ASSISTANT, "reply-" + i + "-" + "Y".repeat(200)));
        }

        Compactor compactor = new Compactor(4);
        TokenBudget budget = new TokenBudget(80, 100, 40, 200);
        TokenMeter meter = new TokenMeter(ModelProfile.defaults());
        List<Message> out = compactor.compact(msgs, budget, meter);

        int tokens = meter.estimatePromptTokens(out, List.of());
        assertThat(tokens).isLessThanOrEqualTo(budget.hardLimit());
        assertThat(out.get(0).getRole()).isEqualTo(Role.SYSTEM);
        assertThat(out.size()).isLessThan(msgs.size());
    }
}
