package com.javaagentharness.feishu;

import com.javaagentharness.safety.SafetyPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 统一管理当前正在等待人类审批的任务。
 * <p>
 * 全局单例便于在 Registry Middleware 与飞书 Webhook 之间共享状态。
 * 高危判定委托 {@link SafetyPolicy}（外置 YAML，支持热加载）。
 */
public class ApprovalManager {

    private static final Logger log = LoggerFactory.getLogger(ApprovalManager.class);

    /** 全局单例，方便在 Registry Middleware 和 Feishu Webhook 之间共享状态。 */
    public static final ApprovalManager GLOBAL = new ApprovalManager(SafetyPolicy.loadDefault());

    private final SafetyPolicy safetyPolicy;

    /** Key 是用于审批的唯一 TaskID，Value 是接收审批结果的 Future（等价于 Go channel）。 */
    private final Map<String, CompletableFuture<ApprovalResult>> pendingTasks = new ConcurrentHashMap<>();

    public ApprovalManager(SafetyPolicy safetyPolicy) {
        this.safetyPolicy = Objects.requireNonNull(safetyPolicy, "safetyPolicy");
    }

    public SafetyPolicy safetyPolicy() {
        return safetyPolicy;
    }

    /**
     * 审批结果包。
     *
     * @param timedOut 是否因等待超时未获应答
     */
    public record ApprovalResult(boolean allowed, String reason, boolean timedOut) {

        public ApprovalResult(boolean allowed, String reason) {
            this(allowed, reason, false);
        }
    }

    /**
     * 发送飞书通知，并阻塞当前线程等待回调结果。
     *
     * @param taskId   审批唯一任务 ID
     * @param toolName 工具名
     * @param args     工具参数
     * @param reporter 飞书 Reporter；为 null 时回退到终端打印（兼容本地 CLI）
     * @return 是否放行及原因
     */
    public ApprovalResult waitForApproval(String taskId, String toolName, String args, FeishuReporter reporter) {
        long timeoutMinutes = safetyPolicy.approvalTimeoutMinutes();

        // 1. 创建用于阻塞当前引擎线程的 Future（complete 一次即可唤醒）
        CompletableFuture<ApprovalResult> future = new CompletableFuture<>();
        pendingTasks.put(taskId, future);

        // 2. 通过 Reporter 向飞书发送请求信息
        // （在实际的高级应用中，这里可以构建一张带有交互 Button 的精致飞书卡片）
        String noticeMsg = String.format("""
                ⚠️ **高危操作审批请求**
                Agent 试图执行以下动作:
                - 工具: %s
                - 参数: %s
                任务 ID: **%s**
                ⏱ 请在 **%d 分钟**内回复，超时将自动拒绝。
                👉 请在此消息下方回复 "approve %s" 或 "reject %s" 来决定是否放行。""",
                toolName, args, taskId, timeoutMinutes, taskId, taskId);

        // 注意：因为 Middleware 的签名里没有带 Reporter，初始化时必须把 reporter 传进来
        if (reporter != null) {
            reporter.sendMsg(noticeMsg);
        } else {
            // 回退到终端打印（兼容本地 CLI 模式）
            System.out.printf("%n\033[31m[需要审批 TaskID: %s]\033[0m %s%n", taskId, noticeMsg);
        }
        log.info("[Approval] 已发送审批请求 (TaskID: {})，最长等待 {} 分钟...",
                taskId, timeoutMinutes);

        try {
            // 3. 阻塞等待飞书 Webhook；超时则按拒绝返回，避免 workspace 永久 busy
            return future.get(timeoutMinutes, TimeUnit.MINUTES);
        } catch (TimeoutException e) {
            log.warn("[Approval] 审批超时未响应 (TaskID: {})，按拒绝处理", taskId);
            return new ApprovalResult(false,
                    String.format("审批超时（%d 分钟内未收到回复），已自动拒绝。", timeoutMinutes),
                    true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[Approval] 等待审批被中断 (TaskID: {})，按拒绝处理", taskId);
            return new ApprovalResult(false, "等待审批被中断，已自动拒绝。");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            log.warn("[Approval] 等待审批失败 (TaskID: {}): {}", taskId, cause.getMessage());
            return new ApprovalResult(false, "等待审批失败: " + cause.getMessage());
        } finally {
            // 4. 获取到结果（或超时/中断）后，清理内存资源
            pendingTasks.remove(taskId);
            future.cancel(false);
        }
    }

    /**
     * 由飞书 Webhook 回调触发，向 Future 发送信号解开阻塞。
     */
    public void resolveApproval(String taskId, boolean allowed, String reason) {
        CompletableFuture<ApprovalResult> future = pendingTasks.get(taskId);
        if (future != null) {
            log.info("[Approval] 收到来自飞书的审批结果 (TaskID: {}, Allowed: {})", taskId, allowed);
            future.complete(new ApprovalResult(allowed, reason));
        } else {
            log.info("[Approval] 找不到对应的 TaskID: {}，可能已超时或处理完毕", taskId);
        }
    }

    /** 是否仍有挂起的审批（测试与运维排查用）。 */
    public boolean hasPending(String taskId) {
        return taskId != null && pendingTasks.containsKey(taskId);
    }

    /**
     * 判断该工具调用是否需要人工审批（规则来自本实例的 {@link SafetyPolicy}，支持热加载）。
     */
    public boolean requiresApproval(String toolName, String args) {
        return safetyPolicy.requiresApproval(toolName, args);
    }

    /**
     * 判断该工具调用是否需要人工审批（规则来自 {@link #GLOBAL} 的策略）。
     */
    public static boolean isDangerousCommand(String toolName, String args) {
        return GLOBAL.requiresApproval(toolName, args);
    }
}
