package com.javaagentharness.feishu;

import com.google.gson.Gson;
import com.lark.oapi.Client;
import com.lark.oapi.service.im.v1.enums.ReceiveIdTypeEnum;
import com.lark.oapi.service.im.v1.model.CreateMessageReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReqBody;
import com.lark.oapi.service.im.v1.model.CreateMessageResp;
import com.javaagentharness.context.RequestContext;
import com.javaagentharness.engine.Reporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * 将引擎的输出格式化后发给飞书。
 * <p>
 * 通过 {@link #CURRENT} 在引擎执行线程上暴露「当前会话 Reporter」，
 * 供 Registry Middleware（如高危审批）在无 Reporter 入参时取用。
 */
public class FeishuReporter implements Reporter {

    private static final Logger log = LoggerFactory.getLogger(FeishuReporter.class);
    private static final Gson GSON = new Gson();

    /** 当前引擎线程绑定的飞书 Reporter；未绑定则为 null。 */
    private static final ThreadLocal<FeishuReporter> CURRENT = new ThreadLocal<>();

    private final Client client;
    private final String chatId;
    /** 流式增量缓冲：飞书无法逐 token 推送，收齐后一次性发送。 */
    private final StringBuilder streamBuf = new StringBuilder();

    public FeishuReporter(Client client, String chatId) {
        this.client = client;
        this.chatId = chatId;
    }

    /** 当前线程绑定的 Reporter；CLI / 未绑定时为 null。 */
    public static FeishuReporter current() {
        return CURRENT.get();
    }

    /** 在引擎执行线程上绑定，供 Middleware 取用。 */
    @Override
    public void bind() {
        CURRENT.set(this);
    }

    /** 解除当前线程绑定。 */
    @Override
    public void unbind() {
        CURRENT.remove();
    }

    /** 封装调用飞书 OpenAPI 发送文本消息。 */
    public void sendMsg(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        // 飞书文本消息体建议控制长度，过长会导致失败
        String truncated = text.length() > 3000 ? text.substring(0, 3000) + "…" : text;
        String contentStr = GSON.toJson(Map.of("text", truncated));

        CreateMessageReq req = CreateMessageReq.newBuilder()
                .receiveIdType(ReceiveIdTypeEnum.CHAT_ID.getValue())
                .createMessageReqBody(CreateMessageReqBody.newBuilder()
                        .receiveId(chatId)
                        .msgType("text")
                        .content(contentStr)
                        .build())
                .build();

        try {
            CreateMessageResp resp = client.im().message().create(req);
            if (resp == null || !resp.success()) {
                log.error("[Feishu] 发送失败 chatId={}, code={}, msg={}, reqId={}",
                        chatId,
                        resp == null ? null : resp.getCode(),
                        resp == null ? null : resp.getMsg(),
                        resp == null ? null : resp.getRequestId());
            } else {
                log.info("[Feishu] 发送成功 chatId={}, len={}", chatId, truncated.length());
            }
        } catch (Exception e) {
            log.error("[Feishu] 发送异常 chatId={}: {}", chatId, e.getMessage(), e);
        }
    }

    @Override
    public void onThinking(RequestContext context) {
        sendMsg("🤔 模型正在慢思考 (Thinking)...");
    }

    @Override
    public void onToolCall(RequestContext context, String toolName, String args) {
        sendMsg(String.format("🛠️ 正在执行工具：%s\n参数：%s", toolName, args));
    }

    @Override
    public void onToolResult(RequestContext context, String toolName, String result, boolean isError) {
        if (isError) {
            sendMsg(String.format("⚠️ 执行报错 (%s)：\n%s", toolName, result));
        } else {
            sendMsg(String.format("✅ 执行成功 (%s)", toolName));
        }
    }

    @Override
    public void onMessageStart(RequestContext context) {
        streamBuf.setLength(0);
    }

    @Override
    public void onMessageDelta(RequestContext context, String delta) {
        if (delta != null && !delta.isEmpty()) {
            streamBuf.append(delta);
        }
    }

    @Override
    public void onMessageEnd(RequestContext context) {
        if (streamBuf.length() > 0) {
            sendMsg(streamBuf.toString());
            streamBuf.setLength(0);
        }
    }

    @Override
    public void onMessage(RequestContext context, String content) {
        sendMsg(content);
    }
}
