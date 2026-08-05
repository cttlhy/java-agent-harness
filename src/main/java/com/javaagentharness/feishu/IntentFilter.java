package com.javaagentharness.feishu;

import com.lark.oapi.service.im.v1.model.MentionEvent;
import com.lark.oapi.service.im.v1.model.UserId;

import java.util.regex.Pattern;

/**
 * 渠道层意图拦截：群聊闲聊不唤醒 Main Loop。
 * <p>
 * 规则优先级（确定性、零 Token）：
 * <ol>
 *   <li>审批 / 取消口令 — 始终放行（可不 @）</li>
 *   <li>单聊 {@code p2p} — 始终放行</li>
 *   <li>群聊且 @ 了本机器人 — 放行</li>
 *   <li>群聊且文本含明确运维/物理操作意图 — 放行</li>
 *   <li>其余群聊消息 — 忽略</li>
 * </ol>
 */
public final class IntentFilter {

    /** 飞书单聊。 */
    static final String CHAT_TYPE_P2P = "p2p";
    /** 飞书群聊。 */
    static final String CHAT_TYPE_GROUP = "group";

    /**
     * 明确运维意图：保守匹配，避免「帮我看看中午吃什么」一类闲聊误触发。
     */
    private static final Pattern EXPLICIT_OPS_INTENT = Pattern.compile(
            "(?i)(重启(服务|进程|容器|机器|nginx|应用)|查看日志|排查(故障|问题|异常)|"
                    + "修改配置|部署|回滚|执行命令|删(除)?文件|写(入)?文件|"
                    + "查(磁盘|内存|CPU|负载|端口)|改\\s*nginx|"
                    + "systemctl|kubectl|docker\\s+(ps|logs|restart|compose)|"
                    + "nginx\\s+-s|/cancel)");

    private IntentFilter() {
    }

    /**
     * @param chatType   飞书 {@code chat_type}（{@code p2p} / {@code group}）；未知时按群聊从严处理
     * @param mentions   消息 mentions；用原始数组判断 @，勿用剥除后的纯文本
     * @param prompt     已提取的用户文本（可已去掉 mention 占位符）
     * @param botOpenId  本机器人 open_id；为空时凡 {@code mentioned_type=bot} 即视为命中
     * @return true 表示应进入后续 dispatch / Main Loop
     */
    public static boolean shouldWakeAgent(
            String chatType,
            MentionEvent[] mentions,
            String prompt,
            String botOpenId) {
        if (isControlCommand(prompt)) {
            return true;
        }
        if (isDirectChat(chatType)) {
            return true;
        }
        if (isBotMentioned(mentions, botOpenId)) {
            return true;
        }
        return hasExplicitOpsIntent(prompt);
    }

    static boolean isDirectChat(String chatType) {
        return chatType != null && CHAT_TYPE_P2P.equalsIgnoreCase(chatType.trim());
    }

    static boolean isGroupChat(String chatType) {
        if (chatType == null || chatType.isBlank()) {
            // 缺省按群聊处理，避免未知类型误放行闲聊
            return true;
        }
        return CHAT_TYPE_GROUP.equalsIgnoreCase(chatType.trim());
    }

    /**
     * 审批 / 取消口令：与 {@link FeishuBot} 行为对齐，群内可不 @。
     */
    static boolean isControlCommand(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            return false;
        }
        String trimmed = prompt.trim();
        if (trimmed.startsWith("approve ") || trimmed.startsWith("reject ")) {
            return true;
        }
        return FeishuBot.isCancelCommand(trimmed);
    }

    /**
     * 是否 @ 了本机器人。依据 mentions 结构字段，不依赖正文里的 @ 文本。
     */
    static boolean isBotMentioned(MentionEvent[] mentions, String botOpenId) {
        if (mentions == null || mentions.length == 0) {
            return false;
        }
        String expectedOpenId = blankToNull(botOpenId);
        for (MentionEvent mention : mentions) {
            if (mention == null) {
                continue;
            }
            if (!isBotMentionType(mention.getMentionedType())) {
                continue;
            }
            if (expectedOpenId == null) {
                return true;
            }
            String openId = extractOpenId(mention.getId());
            if (expectedOpenId.equals(openId)) {
                return true;
            }
        }
        return false;
    }

    static boolean hasExplicitOpsIntent(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            return false;
        }
        String trimmed = prompt.trim();
        if (trimmed.startsWith("/") && trimmed.length() > 1) {
            return true;
        }
        return EXPLICIT_OPS_INTENT.matcher(trimmed).find();
    }

    private static boolean isBotMentionType(String mentionedType) {
        return mentionedType != null && "bot".equalsIgnoreCase(mentionedType.trim());
    }

    private static String extractOpenId(UserId id) {
        if (id == null) {
            return null;
        }
        return blankToNull(id.getOpenId());
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
