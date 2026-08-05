package com.javaagentharness.feishu;

import com.lark.oapi.service.im.v1.model.MentionEvent;
import com.lark.oapi.service.im.v1.model.UserId;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntentFilterTest {

    private static final String BOT_OPEN_ID = "ou_bot_self";

    @Test
    void p2pAlwaysWakesEvenWithoutMention() {
        assertTrue(IntentFilter.shouldWakeAgent(
                "p2p", null, "今天中午吃什么？", BOT_OPEN_ID));
    }

    @Test
    void groupChitchatWithoutMentionIsIgnored() {
        assertFalse(IntentFilter.shouldWakeAgent(
                "group", null, "今天中午吃什么？", BOT_OPEN_ID));
        assertFalse(IntentFilter.shouldWakeAgent(
                "group", userMention("ou_someone"), "又双叒挂了真无语", BOT_OPEN_ID));
    }

    @Test
    void groupWithBotMentionWakes() {
        assertTrue(IntentFilter.shouldWakeAgent(
                "group",
                botMention(BOT_OPEN_ID),
                "帮我看看 nginx 配置",
                BOT_OPEN_ID));
    }

    @Test
    void groupWithOtherBotMentionIgnoredWhenOpenIdConfigured() {
        assertFalse(IntentFilter.shouldWakeAgent(
                "group",
                botMention("ou_other_bot"),
                "帮我看看 nginx 配置",
                BOT_OPEN_ID));
    }

    @Test
    void groupAnyBotMentionWakesWhenOpenIdNotConfigured() {
        assertTrue(IntentFilter.shouldWakeAgent(
                "group",
                botMention("ou_any_bot"),
                "查一下磁盘",
                null));
    }

    @Test
    void controlCommandsWakeWithoutMention() {
        assertTrue(IntentFilter.shouldWakeAgent(
                "group", null, "approve task-123", BOT_OPEN_ID));
        assertTrue(IntentFilter.shouldWakeAgent(
                "group", null, "reject task-123", BOT_OPEN_ID));
        assertTrue(IntentFilter.shouldWakeAgent(
                "group", null, "/cancel", BOT_OPEN_ID));
        assertTrue(IntentFilter.shouldWakeAgent(
                "group", null, "取消", BOT_OPEN_ID));
    }

    @Test
    void explicitOpsIntentWakesWithoutMention() {
        assertTrue(IntentFilter.shouldWakeAgent(
                "group", null, "请帮我查看日志", BOT_OPEN_ID));
        assertTrue(IntentFilter.shouldWakeAgent(
                "group", null, "重启服务 api-gateway", BOT_OPEN_ID));
        assertTrue(IntentFilter.shouldWakeAgent(
                "group", null, "kubectl get pods", BOT_OPEN_ID));
        assertTrue(IntentFilter.shouldWakeAgent(
                "group", null, "/status", BOT_OPEN_ID));
    }

    @Test
    void softHelpRequestWithoutOpsKeywordIsIgnored() {
        assertFalse(IntentFilter.shouldWakeAgent(
                "group", null, "帮我看看今天中午吃什么", BOT_OPEN_ID));
    }

    @Test
    void unknownChatTypeTreatedAsGroup() {
        assertFalse(IntentFilter.shouldWakeAgent(
                null, null, "随便聊聊", BOT_OPEN_ID));
        assertTrue(IntentFilter.shouldWakeAgent(
                null, botMention(BOT_OPEN_ID), "查一下端口", BOT_OPEN_ID));
    }

    private static MentionEvent[] botMention(String openId) {
        MentionEvent mention = new MentionEvent();
        mention.setKey("@_user_1");
        mention.setMentionedType("bot");
        UserId id = new UserId();
        id.setOpenId(openId);
        mention.setId(id);
        return new MentionEvent[]{mention};
    }

    private static MentionEvent[] userMention(String openId) {
        MentionEvent mention = new MentionEvent();
        mention.setKey("@_user_1");
        mention.setMentionedType("user");
        UserId id = new UserId();
        id.setOpenId(openId);
        mention.setId(id);
        return new MentionEvent[]{mention};
    }
}
