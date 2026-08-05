package com.javaagentharness.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import com.javaagentharness.schema.ToolCall;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CompactorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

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
        assertThat(out.get(3).getContent()).contains("早期的工具输出已被系统强制清理");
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
