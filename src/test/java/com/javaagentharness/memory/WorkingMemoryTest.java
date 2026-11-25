package com.javaagentharness.memory;

import com.javaagentharness.schema.Message;
import com.javaagentharness.schema.Role;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WorkingMemoryTest {

    private final TokenMeter meter = new TokenMeter(ModelProfile.defaults());

    @Test
    void selectsRecentMessagesWithinTokenBudget() {
        List<Message> history = List.of(
                new Message(Role.USER, "旧消息AAA"),
                new Message(Role.ASSISTANT, "旧回复"),
                new Message(Role.USER, "新消息BBB"),
                new Message(Role.ASSISTANT, "新回复"));

        List<Message> selected = WorkingMemory.select(history, 20, 10, meter);

        assertThat(selected).isNotEmpty();
        assertThat(selected.get(selected.size() - 1).getContent()).isEqualTo("新回复");
        int tokens = selected.stream().mapToInt(meter::estimateMessage).sum();
        assertThat(tokens).isLessThanOrEqualTo(20);
    }

    @Test
    void pinsEarlyUserRequestWhenTruncated() {
        List<Message> history = new ArrayList<>();
        history.add(new Message(Role.USER, "请记住密钥 SECRET-XYZ"));
        history.add(new Message(Role.ASSISTANT, "已记下"));
        for (int i = 0; i < 20; i++) {
            history.add(new Message(Role.USER, "闲聊" + i));
            history.add(new Message(Role.ASSISTANT, "嗯" + i));
        }

        List<Message> selected = WorkingMemory.select(history, 80, 6, meter);

        assertThat(selected.get(0).getContent()).contains("会话早期上下文");
        assertThat(selected.get(0).getContent()).contains("SECRET-XYZ");
    }

    @Test
    void goalExcerptSkipsHarnessNotesAndUnwrapsPinnedAnchor() {
        List<Message> history = List.of(
                new Message(Role.USER, "[TODO SNAPSHOT]\n- [ ] 1: 顺手重构"),
                new Message(Role.USER, "[会话早期上下文]\n用户最初的请求: 只改 version"),
                new Message(Role.ASSISTANT, "好"));

        assertThat(WorkingMemory.goalExcerpt(history, 100)).isEqualTo("只改 version");
    }

    @Test
    void dropsOrphanToolResultAtHead() {
        List<Message> history = List.of(
                new Message(Role.USER, "工具输出", null, "call_1"),
                new Message(Role.USER, "下一问"),
                new Message(Role.ASSISTANT, "回答"));

        List<Message> selected = WorkingMemory.select(history, 10_000, 2, meter);

        assertThat(selected).hasSize(2);
        assertThat(selected.get(0).getToolCallId()).isNull();
        assertThat(selected.get(0).getContent()).isEqualTo("下一问");
    }

    @Test
    void usesTokenMeterAsSingleSourceOfTruth() {
        Message msg = new Message(Role.USER, "hello world");
        int viaMeter = meter.estimateMessage(msg);
        List<Message> selected = WorkingMemory.select(List.of(msg), viaMeter, 1, meter);
        assertThat(selected).hasSize(1);
        assertThat(meter.estimateMessage(selected.get(0))).isLessThanOrEqualTo(viaMeter);
    }
}
