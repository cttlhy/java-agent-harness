package com.javaagentharness.feishu;

import com.lark.oapi.Client;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.EventMessage;
import com.lark.oapi.service.im.v1.model.MentionEvent;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.javaagentharness.scheduler.AgentTask;
import com.javaagentharness.scheduler.SubmitResult;
import com.javaagentharness.scheduler.TaskSnapshot;
import com.javaagentharness.scheduler.WorkspaceTaskScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/**
 * 飞书渠道 Dispatcher：解析消息后交给 {@link WorkspaceTaskScheduler}。
 * <p>
 * 不持有工作区锁，不直接驱动 Main Loop；并发与互斥全部在 Scheduler 层完成。
 * 群聊闲聊由 {@link IntentFilter} 在入口拦截，避免无谓唤醒 Main Loop。
 * 发送 {@code /cancel} 可请求中止当前 workDir 上正在执行的任务；
 * 发送 {@code approve <taskId>} / {@code reject <taskId>} 可解除
 * {@link ApprovalManager} 上挂起的高危操作审批。
 */
public class FeishuBot {

    private static final Logger log = LoggerFactory.getLogger(FeishuBot.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZONE);

    private final Client client;
    private final String appId;
    private final String appSecret;
    /** 本机器人 open_id；可选，用于群聊多 bot 时精确匹配 @。 */
    private final String botOpenId;
    private final WorkspaceTaskScheduler scheduler;
    /** 本机器人绑定的默认工作区（后续可按 chat 映射到不同目录）。 */
    private final String workDir;

    public FeishuBot(WorkspaceTaskScheduler scheduler, String workDir) {
        this(scheduler, workDir, System.getenv("FEISHU_APP_ID"), System.getenv("FEISHU_APP_SECRET"));
    }

    public FeishuBot(
            WorkspaceTaskScheduler scheduler,
            String workDir,
            String appId,
            String appSecret) {
        this(scheduler, workDir, appId, appSecret, System.getenv("FEISHU_BOT_OPEN_ID"));
    }

    public FeishuBot(
            WorkspaceTaskScheduler scheduler,
            String workDir,
            String appId,
            String appSecret,
            String botOpenId) {
        if (appId == null || appId.isBlank() || appSecret == null || appSecret.isBlank()) {
            throw new IllegalStateException("请设置 FEISHU_APP_ID 和 FEISHU_APP_SECRET");
        }
        this.scheduler = scheduler;
        this.workDir = WorkspaceTaskScheduler.normalizeWorkDir(workDir);
        this.appId = appId;
        this.appSecret = appSecret;
        this.botOpenId = blankToNull(botOpenId);
        this.client = Client.newBuilder(appId, appSecret).build();
        log.info("[Feishu] 凭证已加载, appId={}, botOpenId={}, workDir={}, policy={}",
                mask(appId),
                this.botOpenId == null ? "(any-bot-mention)" : mask(this.botOpenId),
                this.workDir,
                scheduler.policy());
    }

    public Client getClient() {
        return client;
    }

    /**
     * 启动 WebSocket 长连接（阻塞当前线程，直至进程退出）。
     * <p>
     * 飞书开发者后台事件订阅方式请选择「使用长连接接收事件」。
     */
    public void startLongConnection() {
        EventDispatcher dispatcher = createEventDispatcher(/* longConnection */ true);
        com.lark.oapi.ws.Client wsClient = new com.lark.oapi.ws.Client.Builder(appId, appSecret)
                .eventHandler(dispatcher)
                .build();
        log.info("[Feishu] 正在建立长连接... 看到 connected to wss:// 后再在飞书里发消息");
        wsClient.start();
    }

    /**
     * HTTP Webhook 模式的事件调度器（需要公网回调地址时使用）。
     */
    public EventDispatcher getEventDispatcher() {
        return createEventDispatcher(/* longConnection */ false);
    }

    private EventDispatcher createEventDispatcher(boolean longConnection) {
        String verifyToken = longConnection ? "" : envOrEmpty("FEISHU_VERIFY_TOKEN");
        String encryptKey = longConnection ? "" : envOrEmpty("FEISHU_ENCRYPT_KEY");

        return EventDispatcher.newBuilder(verifyToken, encryptKey)
                .onP2MessageReceiveV1(new ImService.P2MessageReceiveV1Handler() {
                    @Override
                    public void handle(P2MessageReceiveV1 event) {
                        log.info("[Feishu] 收到 im.message.receive_v1 事件");
                        if (event.getEvent() == null || event.getEvent().getMessage() == null) {
                            log.warn("[Feishu] 事件体为空，忽略");
                            return;
                        }
                        EventMessage message = event.getEvent().getMessage();
                        String chatId = message.getChatId();
                        String chatType = message.getChatType();
                        String rawContent = message.getContent();
                        MentionEvent[] mentions = message.getMentions();
                        String contentStr = extractTextContent(rawContent, mentions);
                        String senderId = extractSenderOpenId(event);

                        log.info("[Feishu] chatId={}, chatType={}, msgType={}, sender={}, raw={}, prompt=[{}]",
                                chatId,
                                chatType,
                                message.getMessageType(),
                                senderId,
                                rawContent,
                                contentStr);

                        if (chatId == null || chatId.isBlank()) {
                            log.warn("[Feishu] chatId 为空，忽略");
                            return;
                        }
                        if (contentStr.isBlank()) {
                            log.warn("[Feishu] 文本为空（可能只有 @，没有正文），忽略");
                            return;
                        }

                        // 意图拦截：群聊闲聊不进 Scheduler / Main Loop
                        if (!IntentFilter.shouldWakeAgent(chatType, mentions, contentStr, botOpenId)) {
                            log.info("[Feishu] 意图过滤：忽略闲聊 chatId={}, chatType={}, prompt=[{}]",
                                    chatId, chatType, contentStr);
                            return;
                        }

                        // 调度在 Scheduler 分片线程执行；此处只做轻量受理，避免阻塞飞书回调
                        dispatch(chatId, senderId, contentStr);
                    }
                })
                .onP2MessageReadV1(new ImService.P2MessageReadV1Handler() {
                    @Override
                    public void handle(com.lark.oapi.service.im.v1.model.P2MessageReadV1 event) {
                        // 消息已读事件，静默忽略
                    }
                })
                .build();
    }

    void dispatch(String chatId, String senderId, String prompt) {
        FeishuReporter reporter = new FeishuReporter(client, chatId);

        // 拦截人工审批口令：唤醒挂起在 ApprovalManager 上的引擎线程，不进入 Scheduler
        if (handleApprovalCommand(chatId, prompt, reporter)) {
            return;
        }

        if (isCancelCommand(prompt)) {
            handleCancel(reporter);
            return;
        }

        AgentTask task = new AgentTask(workDir, prompt, senderId, senderId, reporter, chatId);
        SubmitResult result = scheduler.submit(task);
        if (result instanceof SubmitResult.Rejected rejected) {
            log.warn("[Feishu] 任务被拒 chatId={}, sender={}, holder={}",
                    chatId, senderId, rejected.current().ownerLabel());
            reporter.sendMsg(formatBusyMessage(rejected.current()));
            return;
        }

        SubmitResult.Accepted accepted = (SubmitResult.Accepted) result;
        if (accepted.queued()) {
            reporter.sendMsg(String.format(
                    "⏳ 已加入队列（前方还有 %d 个任务）\n发起人: %s\n指令: %s",
                    accepted.snapshot().queueDepth(),
                    accepted.snapshot().ownerLabel(),
                    accepted.snapshot().prompt()));
        } else {
            reporter.sendMsg(String.format(
                    "🚀 开始执行（发起人: %s）\n指令: %s",
                    accepted.snapshot().ownerLabel(),
                    accepted.snapshot().prompt()));
        }
    }

    /**
     * 处理 {@code approve <taskId>} / {@code reject <taskId>} 审批口令。
     *
     * @return true 表示已消费该消息，调用方不应再提交 Agent 任务
     */
    boolean handleApprovalCommand(String chatId, String prompt, FeishuReporter reporter) {
        if (prompt == null) {
            return false;
        }
        String trimmed = prompt.trim();
        if (trimmed.startsWith("approve ")) {
            String taskId = trimmed.substring("approve ".length()).trim();
            if (taskId.isEmpty()) {
                reporter.sendMsg("⚠️ 用法: approve <任务ID>");
                return true;
            }
            ApprovalManager.GLOBAL.resolveApproval(taskId, true, "人类管理员已批准操作");
            log.info("[Feishu] 会话 {}: ✅ 已为您批准任务 {}", chatId, taskId);
            reporter.sendMsg(String.format("✅ 已批准任务 %s", taskId));
            return true;
        }
        if (trimmed.startsWith("reject ")) {
            String taskId = trimmed.substring("reject ".length()).trim();
            if (taskId.isEmpty()) {
                reporter.sendMsg("⚠️ 用法: reject <任务ID>");
                return true;
            }
            ApprovalManager.GLOBAL.resolveApproval(
                    taskId, false, "人类管理员认为该操作存在极高风险，已无情拒绝");
            log.info("[Feishu] 会话 {}: 🚫 已拒绝任务 {}", chatId, taskId);
            reporter.sendMsg(String.format("🚫 已拒绝任务 %s", taskId));
            return true;
        }
        return false;
    }

    private void handleCancel(FeishuReporter reporter) {
        Optional<TaskSnapshot> cancelled = scheduler.requestCancel(workDir);
        if (cancelled.isEmpty()) {
            reporter.sendMsg("ℹ️ 当前没有正在执行的任务。");
            return;
        }
        TaskSnapshot holder = cancelled.get();
        reporter.sendMsg(String.format(
                "🛑 已请求取消当前任务。\n发起人: %s\n开始时间: %s\n指令: %s\n（引擎将在下一个检查点停止）",
                holder.ownerLabel(),
                TIME_FMT.format(holder.startedAt()),
                holder.prompt()));
        log.info("[Feishu] 请求取消任务: owner={}, prompt=[{}]", holder.ownerLabel(), holder.prompt());
    }

    static boolean isCancelCommand(String prompt) {
        if (prompt == null) {
            return false;
        }
        String normalized = prompt.trim().toLowerCase();
        return "/cancel".equals(normalized)
                || "cancel".equals(normalized)
                || "取消".equals(prompt.trim());
    }

    static String formatBusyMessage(TaskSnapshot holder) {
        return String.format(
                "🔒 当前已有任务正在执行中\n发起人: %s\n开始时间: %s\n指令: %s\n\n你的指令已被拒绝，未执行。如需接管请先发送 /cancel",
                holder.ownerLabel(),
                TIME_FMT.format(holder.startedAt()),
                holder.prompt());
    }

    static String extractSenderOpenId(P2MessageReceiveV1 event) {
        try {
            if (event.getEvent() == null
                    || event.getEvent().getSender() == null
                    || event.getEvent().getSender().getSenderId() == null) {
                return "unknown";
            }
            String openId = event.getEvent().getSender().getSenderId().getOpenId();
            if (openId != null && !openId.isBlank()) {
                return openId;
            }
            String userId = event.getEvent().getSender().getSenderId().getUserId();
            if (userId != null && !userId.isBlank()) {
                return userId;
            }
        } catch (Exception e) {
            log.warn("[Feishu] 提取发送者 ID 失败: {}", e.getMessage());
        }
        return "unknown";
    }

    /**
     * 从飞书消息 JSON 提取文本，并去掉 @_user_1 等 mention 占位符。
     */
    static String extractTextContent(String contentJson, MentionEvent[] mentions) {
        if (contentJson == null) {
            return "";
        }
        String text = contentJson.trim();
        if (text.startsWith("{\"text\":\"") && text.endsWith("\"}")) {
            text = text.substring(9, text.length() - 2);
        } else if (text.contains("\"text\"")) {
            int i = text.indexOf("\"text\":\"");
            if (i >= 0) {
                int start = i + 8;
                int end = text.indexOf('"', start);
                if (end > start) {
                    text = text.substring(start, end);
                }
            }
        }

        if (mentions != null) {
            for (MentionEvent mention : mentions) {
                if (mention != null && mention.getKey() != null) {
                    text = text.replace(mention.getKey(), "");
                }
            }
        }
        text = text.replaceAll("@_user_\\d+", "");
        return text.trim();
    }

    static String extractTextContent(String contentJson) {
        return extractTextContent(contentJson, null);
    }

    private static String envOrEmpty(String name) {
        String value = System.getenv(name);
        return value == null ? "" : value;
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String mask(String appId) {
        if (appId.length() <= 8) {
            return "****";
        }
        return appId.substring(0, 4) + "****" + appId.substring(appId.length() - 4);
    }
}
